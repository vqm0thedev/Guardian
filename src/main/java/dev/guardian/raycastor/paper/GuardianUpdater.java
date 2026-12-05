package dev.guardian.raycastor.paper;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.InvalidDescriptionException;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.scheduler.BukkitTask;
import org.slf4j.Logger;
import org.spigotmc.SpigotConfig;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;

final class GuardianUpdater implements AutoCloseable {
    private static final long POLL_SECONDS = 30;
    private static final long STARTUP_WAIT_SECONDS = 3;
    private static final String DEFAULT_REPOSITORY = "vqm0thedev/Guardian";
    private static final String PREVIOUS_DEFAULT_REPOSITORY = "BlacknetSystem/Guardian";
    private static final int MAX_DESCRIPTOR_BYTES = 64 * 1024;

    private final GuardianPlugin plugin;
    private final Logger logger;
    private final GitHubReleases releases;
    private final GitHubReleases.Version bootstrapVersion;
    private final Path stagedJar;
    private final Path coreDirectory;
    private final String name;
    private final String mainClass;
    private final String apiVersion;
    private final ScheduledExecutorService worker;
    private final Future<?> firstCheck;
    private final BukkitTask applyTask;
    private final boolean live;
    private final boolean restartWhenEmpty;
    private final Object lifecycle = new Object();
    private volatile GitHubReleases.Asset pending;
    private volatile LiveUpdate pendingLive;
    private volatile GitHubReleases.Asset rejected;
    private volatile boolean closed;
    private String etag;
    private String lastFailure;
    private boolean warnedAboutScript;

    private GuardianUpdater(GuardianPlugin plugin, String repository, GitHubReleases.Version installed,
                            Path stagedJar, boolean live, boolean restartWhenEmpty) {
        this.plugin = plugin;
        logger = plugin.getSLF4JLogger();
        releases = new GitHubReleases(repository, System.getenv("GUARDIAN_GITHUB_TOKEN"));
        bootstrapVersion = installed;
        this.stagedJar = stagedJar;
        coreDirectory = plugin.getDataFolder().toPath().resolve("core");
        this.live = live;
        this.restartWhenEmpty = restartWhenEmpty;
        name = plugin.getPluginMeta().getName();
        mainClass = plugin.getPluginMeta().getMainClass();
        apiVersion = plugin.getPluginMeta().getAPIVersion();
        applyTask = live || restartWhenEmpty
                ? plugin.getServer().getScheduler().runTaskTimer(plugin, () -> applyIfReady(false), 20L, 20L) : null;
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "GuardianRaycastor-Updater");
            thread.setDaemon(true);
            return thread;
        });
        logger.info("Checking {} for Guardian releases every {} seconds", repository, POLL_SECONDS);
        firstCheck = worker.submit(this::check);
        worker.scheduleWithFixedDelay(this::check, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    static GuardianUpdater start(GuardianPlugin plugin, Path runningJar) {
        var configFile = plugin.getDataFolder().toPath().resolve("updater.yml").toFile();
        try {
            if (!configFile.exists()) plugin.saveResource("updater.yml", false);
            var config = new YamlConfiguration();
            config.load(configFile);
            if (config.contains("enabled") && !config.isBoolean("enabled")) {
                throw new IOException("enabled must be true or false");
            }
            if (!config.getBoolean("enabled", true)) return null;
            String repository = config.getString("repository", DEFAULT_REPOSITORY).strip();
            if (PREVIOUS_DEFAULT_REPOSITORY.equalsIgnoreCase(repository)) {
                repository = DEFAULT_REPOSITORY;
            }
            if (!GitHubReleases.REPOSITORY.matcher(repository).matches()) {
                throw new IOException("repository must be a GitHub OWNER/REPO");
            }
            var installed = GitHubReleases.Version.parse(plugin.getPluginMeta().getVersion(), true);
            if (installed == null) throw new IOException("installed version must be X.Y.Z or X.Y.Z-dev");
            boolean restartWhenEmpty = config.getBoolean("restart-when-empty");
            String mode = config.getString("apply-mode", restartWhenEmpty ? "restart" : "live");
            if (!"live".equals(mode) && !"restart".equals(mode)) {
                throw new IOException("apply-mode must be live or restart");
            }
            boolean live = "live".equals(mode);
            Path target = live ? null : stagePath(plugin, runningJar);
            return new GuardianUpdater(plugin, repository, installed, target, live, !live && restartWhenEmpty);
        } catch (IOException | InvalidConfigurationException | IllegalArgumentException exception) {
            plugin.getSLF4JLogger().warn("Guardian updater disabled: {}", exception.getMessage());
            return null;
        }
    }

    private static Path stagePath(GuardianPlugin plugin, Path runningJar) throws IOException {
        String folder = plugin.getServer().getUpdateFolder();
        Path parent = plugin.getServer().getPluginsFolder().toPath().toAbsolutePath().normalize();
        Path directory = plugin.getServer().getUpdateFolderFile().toPath().toAbsolutePath().normalize();
        if (folder.isBlank() || Path.of(folder).normalize().toString().isEmpty() || !parent.equals(directory.getParent())
                || Files.isSymbolicLink(directory)) {
            throw new IOException("a separate Paper settings.update-folder is required in bukkit.yml");
        }
        return directory.resolve(runningJar.getFileName());
    }

    private void check() {
        try {
            GitHubReleases.Version installed = live ? GitHubReleases.Version.parse(plugin.coreVersion(), true) : bootstrapVersion;
            GitHubReleases.Latest latest = releases.latest(etag, installed);
            if (latest == null || closed) return;
            GitHubReleases.Asset asset = latest.asset();
            if (asset != null) {
                if (live) {
                    LiveUpdate queued = pendingLive;
                    if (!asset.equals(rejected) && (queued == null || asset.version().compareTo(queued.asset().version()) > 0)) {
                        stageLive(asset);
                    }
                } else if (pending == null || asset.version().compareTo(pending.version()) > 0) {
                    stage(asset);
                }
            }
            etag = latest.etag();
            lastFailure = null;
        } catch (IOException | RuntimeException exception) {
            String failure = exception.getMessage();
            if (failure == null) failure = exception.getClass().getSimpleName();
            if (!closed && !failure.equals(lastFailure)) logger.warn("Guardian update check failed: {}", failure);
            lastFailure = failure;
        }
    }

    private void stageLive(GitHubReleases.Asset asset) throws IOException {
        Files.createDirectories(coreDirectory);
        Path download = Files.createTempFile(coreDirectory, "release-", ".part");
        try {
            releases.download(asset, download);
            queueLive(download, asset);
        } finally {
            Files.deleteIfExists(download);
        }
    }

    private void queueLive(Path release, GitHubReleases.Asset asset) throws IOException {
        verifyPlugin(release, asset.versionText(), name, mainClass, apiVersion);
        Path prepared = GuardianModules.prepare(release, coreDirectory, asset.versionText());
        synchronized (lifecycle) {
            if (closed || asset.version().compareTo(GitHubReleases.Version.parse(plugin.coreVersion(), true)) <= 0) {
                discardLive(new LiveUpdate(asset, prepared));
                return;
            }
            discardLive(pendingLive);
            pendingLive = new LiveUpdate(asset, prepared);
            logger.info("Guardian core {} verified and queued for activation", asset.versionText());
        }
    }

    void applyAtStartup() {
        if (!live || closed) return;
        try {
            firstCheck.get(STARTUP_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return;
        } catch (TimeoutException exception) {
            logger.info("Guardian release check is still running; continuing Paper startup");
        } catch (ExecutionException exception) {
            logger.warn("Guardian startup release check failed", exception.getCause());
        }
        applyIfReady(true);
    }

    private void applyIfReady(boolean startup) {
        if (!live) {
            restartIfEmpty();
            return;
        }
        synchronized (lifecycle) {
            LiveUpdate update = pendingLive;
            if (closed || update == null) return;
            try {
                if (!plugin.tryApplyCore(update.path(), update.asset().versionText())) return;
                logger.info("Installed Guardian core {} {}", update.asset().versionText(),
                        startup ? "before Paper opened to players" : "without restarting Paper");
            } catch (IOException | ReflectiveOperationException | RuntimeException | Error exception) {
                rejected = update.asset();
                plugin.resumeCoreWork();
                logger.error("Rejected Guardian core {}", update.asset().versionText(), exception);
            }
            pendingLive = null;
            discardLive(update);
        }
    }

    boolean owns(BukkitTask task) {
        return applyTask != null && applyTask.getTaskId() == task.getTaskId();
    }

    private void discardLive(LiveUpdate update) {
        if (update == null) return;
        try {
            Files.deleteIfExists(update.path());
        } catch (IOException exception) {
            logger.warn("Couldn't remove Guardian update candidate {}", update.path(), exception);
        }
    }

    private void stage(GitHubReleases.Asset asset) throws IOException {
        Files.createDirectories(stagedJar.getParent());
        if (Files.exists(stagedJar, LinkOption.NOFOLLOW_LINKS)) {
            if (matches(stagedJar, asset)) {
                verifyPlugin(stagedJar, asset.versionText(), name, mainClass, apiVersion);
                synchronized (lifecycle) {
                    if (!closed) markStaged(asset);
                }
                return;
            }
            if (pending == null || !matches(stagedJar, pending)) {
                throw new IOException("Refusing to replace an existing Paper update at " + stagedJar);
            }
        }
        Path workspace = Files.createTempDirectory(stagedJar.getParent(), ".guardian-");
        Path download = workspace.resolve("download.part");
        try {
            releases.download(asset, download);
            verifyPlugin(download, asset.versionText(), name, mainClass, apiVersion);
            if (Files.exists(stagedJar, LinkOption.NOFOLLOW_LINKS) && (pending == null || !matches(stagedJar, pending))) {
                throw new IOException("Refusing to replace an existing Paper update at " + stagedJar);
            }
            synchronized (lifecycle) {
                if (closed) return;
                Files.move(download, stagedJar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                markStaged(asset);
            }
        } finally {
            Files.deleteIfExists(download);
            Files.deleteIfExists(workspace);
        }
    }

    private static boolean matches(Path file, GitHubReleases.Asset asset) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && GitHubReleases.matches(file, asset);
    }

    private void markStaged(GitHubReleases.Asset asset) {
        pending = asset;
        logger.info("Guardian {} staged for the next Paper restart{}", asset.versionText(),
                restartWhenEmpty ? " (waiting for an empty server)" : "");
    }

    static void verifyPlugin(Path file, String version, String name, String mainClass, String apiVersion) throws IOException {
        try (JarFile jar = new JarFile(file.toFile())) {
            var entry = jar.getJarEntry("plugin.yml");
            if (entry == null || jar.getJarEntry("paper-plugin.yml") != null) {
                throw new IOException("Release is not a Guardian Bukkit plugin JAR");
            }
            try (var input = jar.getInputStream(entry)) {
                byte[] descriptor = input.readNBytes(MAX_DESCRIPTOR_BYTES + 1);
                if (descriptor.length > MAX_DESCRIPTOR_BYTES) throw new IOException("Release plugin.yml is too large");
                var meta = new PluginDescriptionFile(new StringReader(new String(descriptor, StandardCharsets.UTF_8)));
                if (!name.equals(meta.getName()) || !mainClass.equals(meta.getMain()) || !version.equals(meta.getVersion())
                        || !Objects.equals(apiVersion, meta.getAPIVersion())
                        || jar.getJarEntry(mainClass.replace('.', '/') + ".class") == null) {
                    throw new IOException("Release plugin.yml does not match this Guardian plugin and version");
                }
            }
        } catch (InvalidDescriptionException exception) {
            throw new IOException("Release plugin.yml is invalid", exception);
        }
    }

    private void restartIfEmpty() {
        if (pending == null || closed || plugin.getServer().isStopping() || !plugin.getServer().getOnlinePlayers().isEmpty()
                || !Files.isRegularFile(stagedJar, LinkOption.NOFOLLOW_LINKS)) return;
        if (!hasRestartScript()) {
            if (!warnedAboutScript) logger.warn("Guardian update staged; configure a working settings.restart-script in spigot.yml to restart automatically");
            warnedAboutScript = true;
            return;
        }
        applyTask.cancel();
        logger.info("Server is empty; restarting Paper to install the Guardian update");
        plugin.getServer().spigot().restart();
    }

    private static boolean hasRestartScript() {
        String script = SpigotConfig.restartScript;
        try {
            return script != null && !script.isBlank() && Files.isRegularFile(Path.of(script));
        } catch (InvalidPathException exception) {
            return false;
        }
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            closed = true;
            discardLive(pendingLive);
            pendingLive = null;
        }
        if (applyTask != null) applyTask.cancel();
        if (live) plugin.resumeCoreWork();
        worker.shutdownNow();
    }

    private record LiveUpdate(GitHubReleases.Asset asset, Path path) {}
}
