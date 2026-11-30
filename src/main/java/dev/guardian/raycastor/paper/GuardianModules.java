package dev.guardian.raycastor.paper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.jar.Attributes;
import java.util.jar.JarFile;

final class GuardianModules implements AutoCloseable {
    private static final String RESOURCE = "META-INF/guardian-core.jar";
    private static final String ENTRYPOINT = "dev.guardian.raycastor.paper.GuardianCore";
    private static final String CORE_ABI = "1";
    private static final int MAX_CORE_BYTES = 32 * 1024 * 1024;

    private final GuardianPlugin plugin;
    private final Path directory;
    private final Path installedCore;
    private final String bundledVersion;
    private volatile Loaded active;
    private volatile String version;

    GuardianModules(GuardianPlugin plugin) {
        this.plugin = plugin;
        directory = plugin.getDataFolder().toPath().resolve("core");
        installedCore = directory.resolve("active.jar");
        bundledVersion = plugin.getPluginMeta().getVersion();
        version = bundledVersion;
    }

    String version() {
        return version;
    }

    GuardianModule module() {
        Loaded loaded = active;
        return loaded == null ? null : loaded.module();
    }

    void start() throws IOException, ReflectiveOperationException {
        Files.createDirectories(directory);
        if (Files.isRegularFile(installedCore, LinkOption.NOFOLLOW_LINKS)) {
            try {
                String saved = verify(installedCore);
                var newer = GitHubReleases.Version.parse(saved, false);
                var bundled = GitHubReleases.Version.parse(bundledVersion, true);
                if (newer != null && bundled != null && newer.compareTo(bundled) > 0) {
                    try (var input = Files.newInputStream(installedCore)) {
                        activate(input, saved, true);
                    }
                    return;
                }
            } catch (UnsafeState exception) {
                throw exception;
            } catch (IOException | ReflectiveOperationException | RuntimeException | Error exception) {
                GuardianPlugin.LOGGER.warn("Could not start the installed Guardian core; falling back to the bundled core", exception);
            }
        }
        try (var input = plugin.getResource(RESOURCE)) {
            if (input == null) throw new IOException("Bundled Guardian core is missing");
            activate(input, bundledVersion, false);
        }
    }

    private void activate(InputStream input, String nextVersion, boolean trial) throws IOException, ReflectiveOperationException {
        Loaded candidate = load(input, nextVersion);
        try {
            candidate.module().start(plugin, nextVersion, trial);
            active = candidate;
            version = nextVersion;
        } catch (RuntimeException | Error exception) {
            try {
                candidate.module().stop();
            } catch (RuntimeException | Error cleanup) {
                cleanup.addSuppressed(exception);
                halt(cleanup);
                throw new UnsafeState(cleanup);
            } finally {
                discard(candidate);
            }
            throw exception;
        }
    }

    static Path prepare(Path release, Path directory, String version) throws IOException {
        Files.createDirectories(directory);
        try (var jar = new JarFile(release.toFile())) {
            var entry = jar.getJarEntry(RESOURCE);
            if (entry == null) throw new IOException("Release does not include a live core; use apply-mode: restart");
            try (var input = jar.getInputStream(entry)) {
                return copyCore(input, directory, "candidate-", version);
            }
        }
    }

    void install(Path prepared, String nextVersion) throws IOException, ReflectiveOperationException {
        Loaded candidate;
        try (var input = Files.newInputStream(prepared)) {
            candidate = load(input, nextVersion);
        }
        Loaded previous = active;
        try {
            previous.module().stop();
        } catch (RuntimeException | Error exception) {
            discard(candidate);
            halt(exception);
            throw exception;
        }
        try {
            candidate.module().start(plugin, nextVersion, true);
            Files.move(prepared, installedCore, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error exception) {
            try {
                candidate.module().stop();
                previous.module().start(plugin, version, true);
                GuardianPlugin.LOGGER.info("Restored Guardian core {} after rejected update {}", version, nextVersion);
            } catch (RuntimeException | Error rollback) {
                exception.addSuppressed(rollback);
                halt(exception);
            } finally {
                discard(candidate);
            }
            throw exception;
        }
        active = candidate;
        version = nextVersion;
        discard(previous);
    }

    private Loaded load(InputStream input, String nextVersion) throws IOException, ReflectiveOperationException {
        Path runtime = copyCore(input, directory, "runtime-", nextVersion);
        var loader = new URLClassLoader("GuardianCore-" + nextVersion, new URL[]{runtime.toUri().toURL()},
                plugin.getClass().getClassLoader());
        try {
            Class<?> entrypoint = Class.forName(ENTRYPOINT, false, loader);
            if (entrypoint.getClassLoader() != loader || !GuardianModule.class.isAssignableFrom(entrypoint)) {
                throw new IOException("Guardian core entrypoint does not match the bootstrap API");
            }
            return new Loaded(runtime, loader, entrypoint.asSubclass(GuardianModule.class).getConstructor().newInstance());
        } catch (IOException | ReflectiveOperationException | RuntimeException | Error exception) {
            closeLoader(runtime, loader);
            throw exception;
        }
    }

    private static Path copyCore(InputStream input, Path directory, String prefix, String version) throws IOException {
        Path file = Files.createTempFile(directory, prefix, ".jar");
        boolean valid = false;
        try {
            try (var output = Files.newOutputStream(file)) {
                byte[] buffer = new byte[8192];
                int written = 0;
                for (int length; (length = input.read(buffer)) != -1;) {
                    if (length > MAX_CORE_BYTES - written) throw new IOException("Guardian core is too large");
                    output.write(buffer, 0, length);
                    written += length;
                }
            }
            if (!version.equals(verify(file))) throw new IOException("Guardian core version differs from release version");
            valid = true;
            return file;
        } finally {
            if (!valid) Files.deleteIfExists(file);
        }
    }

    private static String verify(Path file) throws IOException {
        if (Files.size(file) > MAX_CORE_BYTES) throw new IOException("Guardian core is too large");
        try (var jar = new JarFile(file.toFile())) {
            var manifest = jar.getManifest();
            if (manifest == null || !CORE_ABI.equals(manifest.getMainAttributes().getValue("Guardian-Core-API"))) {
                throw new IOException("Incompatible Guardian core API; use apply-mode: restart");
            }
            var attributes = manifest.getMainAttributes();
            String version = attributes.getValue(Attributes.Name.IMPLEMENTATION_VERSION);
            if (version == null || attributes.getValue(Attributes.Name.CLASS_PATH) != null
                    || jar.getJarEntry(ENTRYPOINT.replace('.', '/') + ".class") == null) {
                throw new IOException("Invalid Guardian core JAR");
            }
            return version;
        }
    }

    private void halt(Throwable exception) {
        GuardianPlugin.LOGGER.error("Guardian could not restore protection; stopping Paper cleanly", exception);
        plugin.getServer().shutdown();
    }

    private static void discard(Loaded loaded) {
        closeLoader(loaded.path(), loaded.loader());
    }

    private static void closeLoader(Path path, URLClassLoader loader) {
        try {
            loader.close();
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            GuardianPlugin.LOGGER.warn("Could not remove Guardian runtime copy {}", path, exception);
        }
    }

    @Override
    public void close() {
        if (active == null) return;
        try {
            active.module().stop();
        } finally {
            discard(active);
            active = null;
        }
    }

    private record Loaded(Path path, URLClassLoader loader, GuardianModule module) {}

    private static final class UnsafeState extends Error {
        UnsafeState(Throwable cause) {
            super("Could not clean up a failed Guardian core startup", cause);
        }
    }
}
