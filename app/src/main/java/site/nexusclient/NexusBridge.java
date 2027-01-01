package site.nexusclient;

import android.content.Context;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

/**
 * Narrow native bridge for the launcher UI.
 *
 * Only HTTPS requests to the explicit metadata/file hosts below are allowed.
 * Downloads are written inside this app's private files directory and are
 * SHA-1 checked against Mojang's version metadata before being committed.
 */
public final class NexusBridge {
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 45000;
    private static final int MAX_TEXT_BYTES = 16 * 1024 * 1024;
    private static final long MAX_DOWNLOAD_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long MAX_RUNTIME_EXPANDED_BYTES = 1024L * 1024L * 1024L;
    private static final int MAX_RUNTIME_ENTRIES = 250000;

    private static final Set<String> ALLOWED_HOSTS = new HashSet<>(Arrays.asList(
            "piston-meta.mojang.com",
            "launchermeta.mojang.com",
            "piston-data.mojang.com",
            "launcher.mojang.com",
            "libraries.minecraft.net",
            "resources.download.minecraft.net",
            "meta.fabricmc.net",
            "maven.fabricmc.net",
            "meta.quiltmc.org",
            "maven.quiltmc.org",
            "maven.minecraftforge.net",
            "maven.neoforged.net",
            "github.com",
            "api.github.com",
            "release-assets.githubusercontent.com"
    ));

    private final Context context;
    private final WebView webView;
    private final ExecutorService executor = Executors.newFixedThreadPool(3);
    private final Object fileCommitLock = new Object();
    private final Object runtimeInstallLock = new Object();

    public NexusBridge(Context context, WebView webView) {
        this.context = context.getApplicationContext();
        this.webView = webView;
    }

    @JavascriptInterface
    public void fetchText(String rawUrl, String requestId) {
        if (requestId == null || requestId.length() > 80 || rawUrl == null || rawUrl.length() > 2048) return;
        executor.execute(() -> {
            try {
                byte[] bytes = requestBytes(rawUrl, MAX_TEXT_BYTES);
                String body = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                sendResult(requestId, true, body, "");
            } catch (Exception error) {
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    @JavascriptInterface
    public void downloadFile(String rawUrl, String relativePath, String expectedSha1, String requestId) {
        if (requestId == null || requestId.length() > 80 || rawUrl == null || rawUrl.length() > 2048
                || relativePath == null || relativePath.length() > 512) return;
        executor.execute(() -> {
            File partial = null;
            try {
                if (expectedSha1 == null || !expectedSha1.matches("(?i)[0-9a-f]{40}")) {
                    throw new IllegalArgumentException("A valid SHA-1 checksum is required.");
                }
                File destination = resolveInsideApp(relativePath);
                File parent = destination.getParentFile();
                if (parent == null || (!parent.exists() && !parent.mkdirs())) {
                    throw new IllegalStateException("Could not create the download directory.");
                }

                if (destination.isFile() && expectedSha1.equalsIgnoreCase(sha1Of(destination))) {
                    sendResult(requestId, true, destination.getAbsolutePath(), "");
                    return;
                }

                partial = new File(destination.getAbsolutePath() + ".part-" + java.util.UUID.randomUUID());
                downloadTo(rawUrl, partial, requestId);
                String actualSha1 = sha1Of(partial);
                if (!expectedSha1.equalsIgnoreCase(actualSha1)) {
                    throw new IllegalStateException("Checksum verification failed. The incomplete file was rejected.");
                }

                synchronized (fileCommitLock) {
                    if (destination.exists() && !destination.isFile()) {
                        throw new IllegalStateException("The destination exists but is not a regular file.");
                    }
                    // Another request may have completed the same verified file
                    // while this request was downloading it.
                    if (destination.isFile()
                            && expectedSha1.equalsIgnoreCase(sha1Of(destination))) {
                        partial.delete();
                        sendResult(requestId, true, destination.getAbsolutePath(), "");
                        return;
                    }

                    File backup = new File(destination.getAbsolutePath()
                            + ".previous-" + java.util.UUID.randomUUID());
                    boolean backedUp = false;
                    if (destination.exists()) {
                        if (!destination.renameTo(backup)) {
                            throw new IllegalStateException("Could not preserve the previous file.");
                        }
                        backedUp = true;
                    }
                    if (!partial.renameTo(destination)) {
                        if (backedUp && !backup.renameTo(destination)) {
                            throw new IllegalStateException("Could not restore the previous file after an update failure.");
                        }
                        throw new IllegalStateException("Could not finalize the downloaded file.");
                    }
                    if (backedUp) backup.delete();
                }
                sendResult(requestId, true, destination.getAbsolutePath(), "");
            } catch (Exception error) {
                if (partial != null && partial.exists()) partial.delete();
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @JavascriptInterface
    public void downloadRuntime(String version, String requestId) {
        if (requestId == null || requestId.length() > 80 || version == null
                || !version.matches("8|17|21|25")) return;
        executor.execute(() -> {
            synchronized (runtimeInstallLock) {
                File archive = null;
                File staging = null;
                try {
                    String abi = runtimeArchitecture();
                if (abi == null) {
                    throw new IllegalStateException("No compatible Android runtime architecture was found.");
                }
                File root = new File(context.getFilesDir(), "nexusclient");
                File runtimeDir = new File(root, "runtimes");
                if (!runtimeDir.exists() && !runtimeDir.mkdirs()) {
                    throw new IllegalStateException("Could not create runtime storage.");
                }
                File destination = new File(runtimeDir, "java-" + version + "-" + abi);
                File existingJava = new File(destination, "bin/java");
                if (existingJava.isFile() && findJvmLibrary(destination) != null) {
                    sendResult(requestId, true, destination.getAbsolutePath(), "");
                    return;
                }

                String releaseUrl = "https://api.github.com/repos/Project-crafting/openjdk-android-hostcraft/releases/latest";
                JSONObject release = new JSONObject(new String(
                        requestBytes(releaseUrl, MAX_TEXT_BYTES),
                        java.nio.charset.StandardCharsets.UTF_8));
                org.json.JSONArray assets = release.optJSONArray("assets");
                if (assets == null) throw new IllegalStateException("Runtime release metadata has no assets.");
                String assetName = "jre-" + version + "-" + abi + ".tar.xz";
                String downloadUrl = null;
                String expectedDigest = null;
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null || !assetName.equals(asset.optString("name"))) continue;
                    downloadUrl = asset.optString("browser_download_url", null);
                    expectedDigest = asset.optString("digest", null);
                    break;
                }
                if (downloadUrl == null || expectedDigest == null || !expectedDigest.matches("(?i)sha256:[0-9a-f]{64}")) {
                    throw new IllegalStateException("Java " + version + " is not published for " + abi + ".");
                }

                archive = new File(runtimeDir, "." + assetName + ".part");
                if (archive.exists()) archive.delete();
                downloadTo(downloadUrl, archive, requestId);
                String actual = sha256Of(archive);
                String expected = expectedDigest.substring("sha256:".length());
                if (!expected.equalsIgnoreCase(actual)) {
                    throw new IllegalStateException("Java " + version + " SHA-256 verification failed. The archive was rejected.");
                }

                staging = new File(runtimeDir, ".staging-" + version + "-" + abi);
                deleteTree(staging);
                if (!staging.mkdirs()) throw new IllegalStateException("Could not prepare runtime extraction.");
                extractRuntimeArchive(archive, staging);
                File image = new File(staging, "java-" + version + "-openjdk");
                File javaExecutable = new File(image, "bin/java");
                File jvmLibrary = findJvmLibrary(image);
                if (!javaExecutable.isFile() || jvmLibrary == null) {
                    throw new IllegalStateException("The Java " + version + " archive is missing its launcher or HotSpot VM.");
                }
                javaExecutable.setExecutable(true, false);

                File backup = new File(runtimeDir, ".previous-" + version + "-" + abi);
                deleteTree(backup);
                if (destination.exists() && !destination.renameTo(backup)) {
                    throw new IllegalStateException("Could not preserve the previous Java runtime.");
                }
                if (!image.renameTo(destination)) {
                    if (backup.exists()) backup.renameTo(destination);
                    throw new IllegalStateException("Could not activate Java " + version + ".");
                }
                deleteTree(backup);
                deleteTree(staging);
                sendResult(requestId, true, destination.getAbsolutePath(), "");
                } catch (Exception error) {
                    if (staging != null) deleteTree(staging);
                    sendResult(requestId, false, "", safeMessage(error));
                } finally {
                    if (archive != null && archive.exists()) archive.delete();
                }
            }
        });
    }

    private String runtimeArchitecture() {
        String[] abis = android.os.Process.is64Bit()
                ? android.os.Build.SUPPORTED_64_BIT_ABIS
                : android.os.Build.SUPPORTED_32_BIT_ABIS;
        if (abis == null || abis.length == 0) return null;
        String abi = abis[0];
        if ("arm64-v8a".equals(abi)) return "aarch64";
        if ("armeabi-v7a".equals(abi) || "armeabi".equals(abi)) return "arm";
        if ("x86".equals(abi)) return "x86";
        if ("x86_64".equals(abi)) return "x86_64";
        return null;
    }

    static File findJvmLibrary(File root) {
        if (root == null || !root.isDirectory()) return null;
        final String canonicalRoot;
        try {
            canonicalRoot = root.getCanonicalPath();
        } catch (java.io.IOException error) {
            return null;
        }

        String rootPrefix = canonicalRoot + File.separator;
        ArrayDeque<File> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        pending.add(root);
        int visitedDirectories = 0;

        // Canonical-path tracking prevents recursive symbolic-link loops.
        // The cap also bounds work if a malformed runtime has a huge tree.
        while (!pending.isEmpty() && visitedDirectories < MAX_RUNTIME_ENTRIES) {
            File directory = pending.removeLast();
            final String canonicalDirectory;
            try {
                canonicalDirectory = directory.getCanonicalPath();
            } catch (java.io.IOException ignored) {
                continue;
            }
            if (!canonicalDirectory.equals(canonicalRoot)
                    && !canonicalDirectory.startsWith(rootPrefix)) {
                continue;
            }
            if (!visited.add(canonicalDirectory)) continue;
            visitedDirectories++;

            File[] children = directory.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (child.isFile() && "libjvm.so".equals(child.getName())) {
                    try {
                        String canonicalFile = child.getCanonicalPath();
                        if (canonicalFile.startsWith(rootPrefix)) return child;
                    } catch (java.io.IOException ignored) {
                        // Skip unreadable entries and continue searching.
                    }
                } else if (child.isDirectory()) {
                    pending.add(child);
                }
            }
        }
        return null;
    }

    @JavascriptInterface
    public void inspectVersionMetadata(String metadataJson, String requestId) {
        if (requestId == null || requestId.length() > 80
                || metadataJson == null || metadataJson.length() > MAX_TEXT_BYTES) return;
        executor.execute(() -> {
            try {
                String result = NexusRustBackend.inspectVersionMetadata(metadataJson);
                sendResult(requestId, true, result, "");
            } catch (RuntimeException error) {
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    @JavascriptInterface
    public void writeText(String relativePath, String content, String requestId) {
        if (requestId == null || requestId.length() > 80
                || relativePath == null || relativePath.length() > 512
                || content == null || content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) return;
        executor.execute(() -> {
            File temporary = null;
            File backup = null;
            try {
                File destination = resolveInsideApp(relativePath);
                File parent = destination.getParentFile();
                if (parent == null || (!parent.exists() && !parent.mkdirs())) {
                    throw new IllegalStateException("Could not create metadata directory.");
                }
                temporary = new File(destination.getAbsolutePath()
                        + ".tmp-" + java.util.UUID.randomUUID());
                try (FileOutputStream output = new FileOutputStream(temporary, false)) {
                    output.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    output.getFD().sync();
                }

                synchronized (fileCommitLock) {
                    if (destination.exists() && !destination.isFile()) {
                        throw new IllegalStateException("Metadata destination is not a regular file.");
                    }
                    if (destination.exists()) {
                        backup = new File(destination.getAbsolutePath()
                                + ".previous-" + java.util.UUID.randomUUID());
                        if (!destination.renameTo(backup)) {
                            throw new IllegalStateException("Could not preserve existing metadata.");
                        }
                    }
                    if (!temporary.renameTo(destination)) {
                        if (backup != null && backup.exists() && !backup.renameTo(destination)) {
                            throw new IllegalStateException("Could not restore existing metadata.");
                        }
                        throw new IllegalStateException("Could not commit metadata file.");
                    }
                    if (backup != null) backup.delete();
                }
                sendResult(requestId, true, destination.getAbsolutePath(), "");
            } catch (Exception error) {
                if (temporary != null && temporary.exists()) temporary.delete();
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    @JavascriptInterface
    public void readText(String relativePath, String requestId) {
        if (requestId == null || requestId.length() > 80
                || relativePath == null || relativePath.length() > 512) return;
        executor.execute(() -> {
            try {
                File source = resolveInsideApp(relativePath);
                if (!source.isFile()) {
                    throw new IllegalStateException("Requested metadata file does not exist.");
                }
                if (source.length() > MAX_TEXT_BYTES) {
                    throw new IllegalStateException("Requested metadata file exceeds the text size limit.");
                }
                try (InputStream input = new java.io.FileInputStream(source);
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[16384];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        if (output.size() + read > MAX_TEXT_BYTES) {
                            throw new IllegalStateException("Requested metadata file exceeded the text size limit.");
                        }
                        output.write(buffer, 0, read);
                    }
                    sendResult(requestId, true,
                            new String(output.toByteArray(), java.nio.charset.StandardCharsets.UTF_8), "");
                }
            } catch (Exception error) {
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    @JavascriptInterface
    public void probeGraphics(String requestId) {
        if (requestId == null || requestId.length() > 80) return;
        executor.execute(() -> {
            try {
                String profile = NexusGraphicsProfile.collect(context);
                sendResult(requestId, true, profile, "");
            } catch (RuntimeException error) {
                sendResult(requestId, false, "", safeMessage(error));
            }
        });
    }

    @JavascriptInterface
    public String getRuntimeStatus() {
        String abi = runtimeArchitecture();
        File runtimeDir = new File(new File(context.getFilesDir(), "nexusclient"), "runtimes");
        org.json.JSONArray installed = new org.json.JSONArray();
        if (abi != null) {
            for (String version : new String[]{"8", "17", "21", "25"}) {
                File root = new File(runtimeDir, "java-" + version + "-" + abi);
                if (new File(root, "bin/java").isFile() && findJvmLibrary(root) != null) {
                    installed.put(version);
                }
            }
        }
        JSONObject result = new JSONObject();
        try {
            result.put("ready", installed.length() > 0);
            result.put("installed", installed);
            result.put("abi", abi == null ? "unsupported" : abi);
            result.put("process64Bit", android.os.Process.is64Bit());
            result.put("api", android.os.Build.VERSION.SDK_INT);
            result.put("message", installed.length() > 0
                    ? "Installed Java runtimes: " + installed.toString()
                    : "No Java runtime is installed for this device architecture.");
        } catch (Exception ignored) {
            return "{\"ready\":false,\"installed\":[],\"abi\":\"unknown\",\"message\":\"Runtime status unavailable.\"}";
        }
        return result.toString();
    }

    static void extractRuntimeArchive(File archive, File destination) throws Exception {
        String canonicalRoot = destination.getCanonicalPath();
        String rootPath = canonicalRoot + File.separator;
        long expanded = 0L;
        int entryCount = 0;
        try (InputStream file = new java.io.FileInputStream(archive);
             org.tukaani.xz.XZInputStream xz = new org.tukaani.xz.XZInputStream(file);
             org.apache.commons.compress.archivers.tar.TarArchiveInputStream tar =
                     new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(xz)) {
            org.apache.commons.compress.archivers.tar.TarArchiveEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = tar.getNextTarEntry()) != null) {
                if (++entryCount > MAX_RUNTIME_ENTRIES) {
                    throw new IllegalStateException("Runtime archive contains too many entries.");
                }
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("/")
                        || name.indexOf((char) 92) >= 0 || name.indexOf((char) 0) >= 0) {
                    throw new SecurityException("The runtime archive contains an invalid path.");
                }
                File target = new File(destination, name).getCanonicalFile();
                if (!target.getPath().equals(canonicalRoot) && !target.getPath().startsWith(rootPath)) {
                    throw new SecurityException("The runtime archive attempted to write outside its folder.");
                }
                if (entry.isDirectory()) {
                    if (!target.exists() && !target.mkdirs()) throw new IllegalStateException("Could not create runtime directory.");
                    continue;
                }
                File parent = target.getParentFile();
                if (parent == null || (!parent.exists() && !parent.mkdirs())) {
                    throw new IllegalStateException("Could not create runtime file directory.");
                }
                if (entry.isSymbolicLink()) {
                    String link = entry.getLinkName();
                    if (link == null || link.isEmpty() || new File(link).isAbsolute()
                            || link.indexOf((char) 92) >= 0 || link.indexOf((char) 0) >= 0) {
                        throw new SecurityException("Invalid runtime symbolic link target.");
                    }
                    File linkTarget = new File(parent, link).getCanonicalFile();
                    if (!linkTarget.getPath().startsWith(rootPath)
                            || linkTarget.equals(target)) {
                        throw new SecurityException("Unsafe runtime symbolic link.");
                    }
                    android.system.Os.symlink(link, target.getAbsolutePath());
                    continue;
                }
                if (entry.isLink()) {
                    String link = entry.getLinkName();
                    if (link == null || link.isEmpty() || new File(link).isAbsolute()
                            || link.indexOf((char) 92) >= 0 || link.indexOf((char) 0) >= 0) {
                        throw new SecurityException("Invalid runtime hard link target.");
                    }
                    File linkTarget = new File(destination, link).getCanonicalFile();
                    if (!linkTarget.getPath().startsWith(rootPath) || !linkTarget.isFile()) {
                        throw new SecurityException("Unsafe or unresolved runtime hard link.");
                    }
                    android.system.Os.link(linkTarget.getAbsolutePath(), target.getAbsolutePath());
                    continue;
                }
                if (!entry.isFile()) continue;
                long entrySize = entry.getSize();
                if (entrySize < 0L || entrySize > MAX_RUNTIME_EXPANDED_BYTES - expanded) {
                    throw new IllegalStateException("Runtime archive exceeded the extraction size limit.");
                }
                expanded += entrySize;
                long written = 0L;
                try (FileOutputStream output = new FileOutputStream(target, false)) {
                    int read;
                    while ((read = tar.read(buffer)) != -1) {
                        written += read;
                        if (written > entrySize) {
                            throw new IllegalStateException("Runtime archive entry exceeded its declared size.");
                        }
                        output.write(buffer, 0, read);
                    }
                    if (written != entrySize) {
                        throw new IllegalStateException("Runtime archive entry was shorter than its declared size.");
                    }
                    output.getFD().sync();
                }
                if ((entry.getMode() & 0111) != 0) target.setExecutable(true, false);
            }
        }
    }

    private String sha256Of(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        byte[] hash = digest.digest();
        StringBuilder text = new StringBuilder(hash.length * 2);
        for (byte value : hash) text.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return text.toString();
    }

    private void deleteTree(File file) {
        if (file == null) return;
        try {
            android.system.StructStat stat = android.system.Os.lstat(file.getAbsolutePath());
            int type = stat.st_mode & android.system.OsConstants.S_IFMT;
            if (type == android.system.OsConstants.S_IFDIR) {
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) deleteTree(child);
                }
            }
            // lstat does not follow symbolic links, so symlinks are unlinked
            // rather than recursively traversed.
            file.delete();
        } catch (android.system.ErrnoException ignored) {
            // The path no longer exists or cannot be inspected; do not follow it.
        }
    }

    private byte[] requestBytes(String rawUrl, int limit) throws Exception {
        HttpsURLConnection connection = openAllowedConnection(rawUrl);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Metadata server returned HTTP " + status + ".");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (output.size() + read > limit) {
                        throw new IllegalStateException("Metadata response exceeded the size limit.");
                    }
                    output.write(buffer, 0, read);
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    private void downloadTo(String rawUrl, File target, String requestId) throws Exception {
        HttpsURLConnection connection = openAllowedConnection(rawUrl);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Download server returned HTTP " + status + ".");
            }
            long total = parseLong(connection.getHeaderField("Content-Length"), -1L);
            if (total > MAX_DOWNLOAD_BYTES) {
                throw new IllegalStateException("The requested file is larger than the allowed limit.");
            }
            long received = 0L;
            long lastUpdate = 0L;
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(target, false)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    received += read;
                    if (received > MAX_DOWNLOAD_BYTES) {
                        throw new IllegalStateException("The download exceeded the allowed size limit.");
                    }
                    output.write(buffer, 0, read);
                    long now = System.currentTimeMillis();
                    if (now - lastUpdate >= 250L) {
                        sendProgress(requestId, received, total);
                        lastUpdate = now;
                    }
                }
                output.getFD().sync();
            }
            if (total >= 0L && received != total) {
                throw new IllegalStateException("The download ended before all bytes arrived.");
            }
            sendProgress(requestId, received, total);
        } finally {
            connection.disconnect();
        }
    }

    private HttpsURLConnection openAllowedConnection(String rawUrl) throws Exception {
        URL current = new URL(rawUrl);
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (!"https".equalsIgnoreCase(current.getProtocol())
                    || !ALLOWED_HOSTS.contains(current.getHost().toLowerCase(Locale.ROOT))) {
                throw new SecurityException("This download host is not approved by Underskye Launcher.");
            }
            HttpsURLConnection connection = (HttpsURLConnection) current.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", "Underskye Launcher/1.0");
            connection.setRequestProperty("Accept", "application/json, application/xml, application/octet-stream, */*");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setInstanceFollowRedirects(false);
            int status = connection.getResponseCode();
            if (status == HttpURLConnection.HTTP_MOVED_PERM
                    || status == HttpURLConnection.HTTP_MOVED_TEMP
                    || status == HttpURLConnection.HTTP_SEE_OTHER
                    || status == 307 || status == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || redirects == 5) {
                    throw new IllegalStateException("The server returned an invalid redirect.");
                }
                current = new URL(current, location);
                continue;
            }
            return connection;
        }
        throw new IllegalStateException("Too many download redirects.");
    }

    private File resolveInsideApp(String relativePath) throws Exception {
        if (relativePath == null || relativePath.trim().isEmpty()
                || relativePath.startsWith("/") || relativePath.indexOf((char) 92) >= 0
                || relativePath.matches("^[A-Za-z]:.*")) {
            throw new SecurityException("Invalid destination path.");
        }
        String[] parts = relativePath.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new SecurityException("Invalid destination path.");
            }
        }
        File root = new File(context.getFilesDir(), "nexusclient");
        if (!root.exists() && !root.mkdirs()) {
            throw new IllegalStateException("Could not create Underskye Launcher storage.");
        }
        File canonicalRoot = root.getCanonicalFile();
        File destination = new File(canonicalRoot, relativePath).getCanonicalFile();
        String rootPrefix = canonicalRoot.getPath() + File.separator;
        if (!destination.getPath().startsWith(rootPrefix)) {
            throw new SecurityException("The destination is outside Underskye Launcher storage.");
        }
        return destination;
    }

    private String sha1Of(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        byte[] hash = digest.digest();
        StringBuilder text = new StringBuilder(hash.length * 2);
        for (byte value : hash) text.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return text.toString();
    }

    private void sendResult(String requestId, boolean success, String payload, String error) {
        String script = "window.UnderskyeNative&&window.UnderskyeNative.onRequestResult("
                + JSONObject.quote(requestId) + "," + success + ","
                + JSONObject.quote(payload) + "," + JSONObject.quote(error) + ");";
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    private void sendProgress(String requestId, long received, long total) {
        String script = "window.UnderskyeNative&&window.UnderskyeNative.onDownloadProgress("
                + JSONObject.quote(requestId) + "," + received + "," + total + ");";
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    private static long parseLong(String value, long fallback) {
        if (value == null) return fallback;
        try { return Long.parseLong(value); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static String safeMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return "A network or file error occurred.";
        return message.length() > 240 ? message.substring(0, 240) : message;
    }
}
