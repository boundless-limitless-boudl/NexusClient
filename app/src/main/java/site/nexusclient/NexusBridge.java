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
            "release-assets.githubusercontent.com"
    ));

    private final Context context;
    private final WebView webView;
    private final ExecutorService executor = Executors.newFixedThreadPool(3);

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

                partial = new File(destination.getAbsolutePath() + ".part");
                downloadTo(rawUrl, partial, requestId);
                String actualSha1 = sha1Of(partial);
                if (!expectedSha1.equalsIgnoreCase(actualSha1)) {
                    throw new IllegalStateException("Checksum verification failed. The incomplete file was rejected.");
                }
                if (destination.exists() && !destination.delete()) {
                    throw new IllegalStateException("Could not replace the previous file.");
                }
                if (!partial.renameTo(destination)) {
                    throw new IllegalStateException("Could not finalize the downloaded file.");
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
    public void downloadRuntime(String requestId) {
        if (requestId == null || requestId.length() > 80) return;
        executor.execute(() -> {
            File archive = null;
            File staging = null;
            try {
                if (android.os.Build.VERSION.SDK_INT < 29) {
                    throw new IllegalStateException("This Java 21 Android runtime requires Android 10 or newer.");
                }
                String abi = android.os.Build.SUPPORTED_ABIS.length == 0 ? "" : android.os.Build.SUPPORTED_ABIS[0];
                if (!"arm64-v8a".equals(abi)) {
                    throw new IllegalStateException("The first runtime release supports arm64-v8a only. Detected: " + abi);
                }
                File root = new File(context.getFilesDir(), "nexusclient");
                File runtimeDir = new File(root, "runtimes");
                if (!runtimeDir.exists() && !runtimeDir.mkdirs()) {
                    throw new IllegalStateException("Could not create runtime storage.");
                }
                archive = new File(runtimeDir, "jre21-android-arm64.tar.xz.part");
                if (archive.exists()) archive.delete();
                downloadTo("https://github.com/Unxkki/nlauncher-jre-android/releases/download/jre21-21.0.12.8-nl1/jre21-android-arm64.tar.xz", archive, requestId);
                String actual = sha256Of(archive);
                String expected = "60f96068aa26f8d36241de8ff82b13484ee3a4c2033bda6aa1a0008fef7ff869";
                if (!expected.equalsIgnoreCase(actual)) {
                    throw new IllegalStateException("Java runtime SHA-256 verification failed. The archive was rejected.");
                }
                staging = new File(runtimeDir, ".jre21-staging");
                deleteTree(staging);
                if (!staging.mkdirs()) throw new IllegalStateException("Could not prepare runtime extraction.");
                extractRuntimeArchive(archive, staging);
                File image = new File(staging, "jre-21");
                File java = new File(image, "bin/java");
                File jvm = new File(image, "lib/server/libjvm.so");
                if (!java.isFile() || !jvm.isFile()) {
                    throw new IllegalStateException("The downloaded archive is missing the Java launcher or HotSpot VM.");
                }
                java.setExecutable(true, false);
                File destination = new File(runtimeDir, "current");
                File backup = new File(runtimeDir, ".previous");
                deleteTree(backup);
                if (destination.exists() && !destination.renameTo(backup)) {
                    throw new IllegalStateException("Could not preserve the previous Java runtime.");
                }
                if (!image.renameTo(destination)) {
                    if (backup.exists()) backup.renameTo(destination);
                    throw new IllegalStateException("Could not activate the downloaded Java runtime.");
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
        });
    }

    @JavascriptInterface
    public String getRuntimeStatus() {
        File root = new File(new File(context.getFilesDir(), "nexusclient"), "runtimes/current");
        File java = new File(root, "bin/java");
        File jvm = new File(root, "lib/server/libjvm.so");
        boolean ready = java.isFile() && jvm.isFile();
        JSONObject result = new JSONObject();
        try {
            result.put("ready", ready);
            result.put("runtime", ready ? "current" : JSONObject.NULL);
            result.put("message", ready ? "Android Java 21 runtime detected." : "No Android Java runtime is installed.");
            result.put("abi", android.os.Build.SUPPORTED_ABIS.length == 0 ? "unknown" : android.os.Build.SUPPORTED_ABIS[0]);
            result.put("api", android.os.Build.VERSION.SDK_INT);
            result.put("version", ready ? "21.0.12" : JSONObject.NULL);
        } catch (Exception ignored) {
            return "{\"ready\":false,\"message\":\"Runtime status unavailable.\"}";
        }
        return result.toString();
    }

    private void extractRuntimeArchive(File archive, File destination) throws Exception {
        String rootPath = destination.getCanonicalPath() + File.separator;
        long expanded = 0L;
        try (InputStream file = new java.io.FileInputStream(archive);
             org.tukaani.xz.XZInputStream xz = new org.tukaani.xz.XZInputStream(file);
             org.apache.commons.compress.archivers.tar.TarArchiveInputStream tar =
                     new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(xz)) {
            org.apache.commons.compress.archivers.tar.TarArchiveEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = tar.getNextTarEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("\\\\")) {
                    throw new SecurityException("The runtime archive contains an invalid path.");
                }
                File target = new File(destination, name).getCanonicalFile();
                if (!target.getPath().startsWith(rootPath)) {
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
                    File linkTarget = new File(parent, link).getCanonicalFile();
                    if (!linkTarget.getPath().startsWith(rootPath)) throw new SecurityException("Unsafe runtime symbolic link.");
                    android.system.Os.symlink(link, target.getAbsolutePath());
                    continue;
                }
                if (entry.isLink()) {
                    String link = entry.getLinkName();
                    File linkTarget = new File(destination, link).getCanonicalFile();
                    if (!linkTarget.getPath().startsWith(rootPath) || !linkTarget.isFile()) {
                        throw new SecurityException("Unsafe or unresolved runtime hard link.");
                    }
                    android.system.Os.link(linkTarget.getAbsolutePath(), target.getAbsolutePath());
                    continue;
                }
                if (!entry.isFile()) continue;
                expanded += entry.getSize();
                if (expanded > 1024L * 1024L * 1024L) throw new IllegalStateException("Runtime archive exceeded the extraction size limit.");
                try (FileOutputStream output = new FileOutputStream(target, false)) {
                    int read;
                    while ((read = tar.read(buffer)) != -1) output.write(buffer, 0, read);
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
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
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
                throw new SecurityException("This download host is not approved by NexusClient.");
            }
            HttpsURLConnection connection = (HttpsURLConnection) current.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", "NexusClient/1.0");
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
                || relativePath.startsWith("/") || relativePath.contains("\\")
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
            throw new IllegalStateException("Could not create NexusClient storage.");
        }
        File canonicalRoot = root.getCanonicalFile();
        File destination = new File(canonicalRoot, relativePath).getCanonicalFile();
        String rootPrefix = canonicalRoot.getPath() + File.separator;
        if (!destination.getPath().startsWith(rootPrefix)) {
            throw new SecurityException("The destination is outside NexusClient storage.");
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
        String script = "window.NexusNative&&window.NexusNative.onRequestResult("
                + JSONObject.quote(requestId) + "," + success + ","
                + JSONObject.quote(payload) + "," + JSONObject.quote(error) + ");";
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    private void sendProgress(String requestId, long received, long total) {
        String script = "window.NexusNative&&window.NexusNative.onDownloadProgress("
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
