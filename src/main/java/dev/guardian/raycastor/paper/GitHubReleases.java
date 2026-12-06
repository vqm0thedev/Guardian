package dev.guardian.raycastor.paper;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;

final class GitHubReleases {
    static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9-]{1,39}/(?!\\.{1,2}$)[A-Za-z0-9_.-]{1,100}");
    private static final String ASSET_PREFIX = "GuardianRaycastor-Paper-";
    private static final int MAX_RELEASE_BYTES = 1024 * 1024;
    private static final int MAX_ASSET_BYTES = 32 * 1024 * 1024;
    private static final Set<String> ASSET_HOSTS = Set.of("release-assets.githubusercontent.com",
            "objects.githubusercontent.com", "github-releases.githubusercontent.com");
    private static final String API_HOST = "api.github.com";

    private final String api;
    private String token;
    private Instant retryAt = Instant.EPOCH;

    GitHubReleases(String repository, String token) {
        api = "https://api.github.com/repos/" + repository + "/releases/";
        this.token = token;
    }

    Latest latest(String etag, Version installed) throws IOException {
        if (Instant.now().isBefore(retryAt)) return null;
        URI uri = URI.create(api + "latest");
        for (int attempt = 0; attempt < 6; attempt++) {
            HttpURLConnection connection = open(uri, "application/vnd.github+json", true);
            try {
                if (etag != null) connection.setRequestProperty("If-None-Match", etag);
                int status = responseCode(connection);
                if (status == 304) return null;
                if (isRedirect(status)) {
                    // api.github.com answers 301 for a renamed repository; follow it (same host only)
                    uri = apiRedirect(connection.getHeaderField("Location"));
                    continue;
                }
                if (status == 401 && hasToken()) {
                    // a stale or revoked token must not brick updates: retry anonymously
                    rejectToken();
                    continue;
                }
                requireSuccess(connection, status);
                try (InputStream input = connection.getInputStream()) {
                    byte[] body = input.readNBytes(MAX_RELEASE_BYTES + 1);
                    if (body.length > MAX_RELEASE_BYTES) throw new IOException("GitHub release metadata is too large");
                    JsonObject release = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                    return new Latest(connection.getHeaderField("ETag"), select(release, installed));
                } catch (JsonParseException | IllegalStateException | NullPointerException | UnsupportedOperationException
                         | NumberFormatException exception) {
                    throw new IOException("GitHub returned invalid release metadata");
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many GitHub release API redirects");
    }

    static Asset select(JsonObject release, Version installed) throws IOException {
        if (release.get("draft").getAsBoolean() || release.get("prerelease").getAsBoolean()) return null;
        String tag = release.get("tag_name").getAsString();
        Version version = tag.startsWith("v") ? Version.parse(tag.substring(1), false) : null;
        if (version == null || version.compareTo(installed) <= 0) return null;
        String versionText = tag.substring(1);
        String filename = ASSET_PREFIX + versionText + ".jar";
        for (var element : release.getAsJsonArray("assets")) {
            JsonObject asset = element.getAsJsonObject();
            if (!filename.equals(asset.get("name").getAsString())) continue;
            long id = asset.get("id").getAsLong();
            long size = asset.get("size").getAsLong();
            var digest = asset.get("digest");
            if (id <= 0 || size <= 0 || size > MAX_ASSET_BYTES || digest == null || digest.isJsonNull()
                    || !digest.getAsString().matches("sha256:[0-9a-f]{64}")) {
                throw new IOException("Release asset has no valid GitHub SHA-256 digest or is too large");
            }
            return new Asset(id, size, digest.getAsString().substring(7), versionText, version);
        }
        throw new IOException("Latest release does not include " + filename);
    }

    void download(Asset asset, Path destination) throws IOException {
        URI uri = URI.create(api + "assets/" + asset.id());
        for (int redirects = 0; redirects <= 4; redirects++) {
            HttpURLConnection connection = open(uri, "application/octet-stream", redirects == 0 || isApi(uri));
            try {
                int status = responseCode(connection);
                if (isRedirect(status)) {
                    String location = connection.getHeaderField("Location");
                    URI redirect = URI.create(location == null ? "" : location);
                    uri = API_HOST.equals(redirect.getHost()) ? apiRedirect(location) : assetRedirect(location);
                    continue;
                }
                if (status == 401 && hasToken()) {
                    rejectToken();
                    uri = URI.create(api + "assets/" + asset.id());
                    continue;
                }
                requireSuccess(connection, status);
                try (InputStream input = connection.getInputStream()) {
                    copyVerified(input, asset, destination);
                    return;
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many GitHub asset download redirects");
    }

    static URI assetRedirect(String location) throws IOException {
        URI redirect;
        try {
            redirect = URI.create(location == null ? "" : location);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid GitHub asset redirect");
        }
        if (!"https".equals(redirect.getScheme()) || redirect.getHost() == null || !ASSET_HOSTS.contains(redirect.getHost())
                || redirect.getUserInfo() != null || (redirect.getPort() != -1 && redirect.getPort() != 443)) {
            throw new IOException("Refusing a redirect outside GitHub's release asset hosts");
        }
        return redirect;
    }

    /** The API redirects a renamed repository to /repositories/&lt;id&gt;/...; only api.github.com itself is trusted. */
    static URI apiRedirect(String location) throws IOException {
        URI redirect;
        try {
            redirect = URI.create(location == null ? "" : location);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid GitHub API redirect");
        }
        if (!"https".equals(redirect.getScheme()) || !API_HOST.equals(redirect.getHost())
                || redirect.getUserInfo() != null || (redirect.getPort() != -1 && redirect.getPort() != 443)) {
            throw new IOException("Refusing a redirect outside the GitHub API");
        }
        return redirect;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean isApi(URI uri) {
        return API_HOST.equals(uri.getHost());
    }

    private boolean hasToken() {
        return token != null && !token.isBlank();
    }

    private void rejectToken() {
        token = null;
        GuardianPlugin.LOGGER.warn("GitHub rejected GUARDIAN_GITHUB_TOKEN; continuing without it");
    }

    static void copyVerified(InputStream input, Asset asset, Path destination) throws IOException {
        MessageDigest digest = sha256();
        long bytes = 0;
        try (var output = Files.newOutputStream(destination)) {
            byte[] buffer = new byte[8192];
            for (int length; (length = input.read(buffer)) != -1;) {
                bytes += length;
                if (bytes > asset.size()) throw new IOException("Release download exceeded its declared size");
                if (Thread.currentThread().isInterrupted()) throw new IOException("Release download cancelled");
                digest.update(buffer, 0, length);
                output.write(buffer, 0, length);
            }
        }
        if (bytes != asset.size() || !asset.sha256().equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new IOException("Release download failed size or SHA-256 verification");
        }
    }

    static boolean matches(Path file, Asset asset) throws IOException {
        if (Files.size(file) != asset.size()) return false;
        MessageDigest digest = sha256();
        try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
            if (input.transferTo(OutputStream.nullOutputStream()) != asset.size()) return false;
        }
        return asset.sha256().equals(HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    private HttpURLConnection open(URI uri, String accept, boolean githubApi) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setRequestProperty("User-Agent", "GuardianRaycastor-Updater");
        connection.setRequestProperty("Accept", accept);
        if (githubApi) {
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            if (token != null && !token.isBlank()) connection.setRequestProperty("Authorization", "Bearer " + token);
        }
        return connection;
    }

    private static int responseCode(HttpURLConnection connection) throws IOException {
        try {
            return connection.getResponseCode();
        } catch (IOException exception) {
            throw new IOException("Could not connect to GitHub (" + exception.getClass().getSimpleName() + ")");
        }
    }

    private void requireSuccess(HttpURLConnection connection, int status) throws IOException {
        if (status == 200) return;
        if (status == 403 || status == 429) {
            Instant now = Instant.now();
            String delay = connection.getHeaderField("Retry-After");
            String reset = connection.getHeaderField("X-RateLimit-Reset");
            retryAt = now.plusSeconds(60);
            if (delay != null) retryAt = now.plusSeconds(headerSeconds(delay, 60));
            if ("0".equals(connection.getHeaderField("X-RateLimit-Remaining")) && reset != null) {
                Instant limit = Instant.ofEpochSecond(headerSeconds(reset, now.getEpochSecond() + 60));
                if (limit.isAfter(retryAt)) retryAt = limit;
            }
        }
        throw new IOException("GitHub returned HTTP " + status);
    }

    private static long headerSeconds(String header, long fallback) {
        try {
            return Math.clamp(Long.parseLong(header), 0, 253_402_300_799L);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    record Latest(String etag, Asset asset) {}

    record Asset(long id, long size, String sha256, String versionText, Version version) {}

    record Version(int major, int minor, int patch, boolean development) implements Comparable<Version> {
        private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(-dev)?");

        static Version parse(String text, boolean allowDevelopment) {
            var match = VERSION.matcher(text);
            if (!match.matches() || (!allowDevelopment && match.group(4) != null)) return null;
            return new Version(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                    Integer.parseInt(match.group(3)), match.group(4) != null);
        }

        @Override
        public int compareTo(Version other) {
            int order = Integer.compare(major, other.major);
            if (order == 0) order = Integer.compare(minor, other.minor);
            if (order == 0) order = Integer.compare(patch, other.patch);
            if (order == 0) order = Boolean.compare(other.development, development);
            return order;
        }
    }
}
