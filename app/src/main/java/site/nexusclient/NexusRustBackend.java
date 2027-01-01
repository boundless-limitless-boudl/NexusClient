package site.nexusclient;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import org.json.JSONObject;

/** JNI entry point for NexusClient's independently developed Rust backend. */
public final class NexusRustBackend {
    private static final boolean AVAILABLE;

    static {
        boolean loaded;
        try {
            System.loadLibrary("nexus_core");
            loaded = true;
        } catch (UnsatisfiedLinkError error) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private NexusRustBackend() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static String backendInfo() {
        if (!AVAILABLE) return "Nexus Rust Backend unavailable: native library was not loaded.";
        try {
            return nativeBackendInfo();
        } catch (RuntimeException error) {
            return "Nexus Rust Backend JNI call failed: " + error.getMessage();
        }
    }

    /**
     * Produces a memory-aware baseline for the requested Minecraft Java major.
     * These arguments are advisory until the actual JVM launch path consumes them.
     */
    public static String recommendedJvmArgs(Context context, int javaMajor) {
        if (!AVAILABLE) return "ERROR: Nexus Rust backend is unavailable.";
        if (context == null) return "ERROR: Android context is unavailable.";

        try {
            ActivityManager manager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return "ERROR: Android memory service is unavailable.";

            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(memory);

            long totalMb = memory.totalMem / (1024L * 1024L);
            long availableMb = memory.availMem / (1024L * 1024L);
            int total = (int) Math.min(Integer.MAX_VALUE, totalMb);
            int available = (int) Math.min(Integer.MAX_VALUE, availableMb);

            return nativeBuildJvmArgs(
                    total, available, manager.isLowRamDevice(), javaMajor);
        } catch (RuntimeException error) {
            return "ERROR: Could not read Android memory information: " + error.getMessage();
        }
    }

    /**
     * Returns a JSON result from Rust. Host OS is reported as Linux because
     * the Android OpenJDK port uses Linux-compatible Minecraft library rules.
     */
    public static String inspectVersionMetadata(String metadataJson) {
        if (!AVAILABLE) {
            return "{\"ok\":false,\"error\":\"Nexus Rust backend is unavailable.\"}";
        }
        if (metadataJson == null || metadataJson.length() > 16 * 1024 * 1024) {
            return "{\"ok\":false,\"error\":\"Version metadata is missing or too large.\"}";
        }

        String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "";
        String arch;
        switch (abi) {
            case "arm64-v8a":
                arch = "aarch64";
                break;
            case "armeabi-v7a":
                arch = "arm";
                break;
            case "x86":
                arch = "x86";
                break;
            case "x86_64":
                arch = "x86_64";
                break;
            default:
                return "{\"ok\":false,\"error\":\"Unsupported Android ABI for metadata resolution.\"}";
        }

        try {
            return nativeInspectVersionMetadata(metadataJson, "linux", arch);
        } catch (RuntimeException error) {
            String message = error.getMessage() == null
                    ? "Native metadata resolution failed."
                    : error.getMessage().replace("\\", "\\\\").replace("\"", "\\\"");
            return "{\"ok\":false,\"error\":\"" + message + "\"}";
        }
    }

    /**
     * Builds a validated Vanilla launch specification. This is not a game
     * execution method; the Android graphics backend is still required.
     */
    public static String buildVanillaLaunchSpec(
            String metadataJson,
            String planJson,
            String gameDir,
            String assetsDir,
            String assetIndex,
            String nativesDir,
            String classpath,
            String libraryDir,
            String hostOs,
            String hostArch,
            String playerName,
            String playerUuid,
            String accessToken) {
        if (!AVAILABLE) {
            return errorJson("Nexus Rust backend is unavailable.");
        }
        try {
            String hostArch = minecraftArch();
            if (hostArch == null) {
                return errorJson("Unsupported Android ABI for Minecraft launch.");
            }
            return nativeBuildVanillaLaunchSpec(
                    metadataJson, planJson, gameDir, assetsDir, assetIndex,
                    nativesDir, classpath, libraryDir, "linux", hostArch,
                    playerName, playerUuid, accessToken);
        } catch (RuntimeException error) {
            return errorJson(error.getMessage() == null
                    ? "Vanilla launch planning failed." : error.getMessage());
        }
    }

    private static String errorJson(String message) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", message);
            return result.toString();
        } catch (org.json.JSONException ignored) {
            return "{\\"ok\\":false,\\"error\\":\\"Launch planning failed.\\"}";
        }
    }

    private static native String nativeBuildVanillaLaunchSpec(
            String metadataJson,
            String planJson,
            String gameDir,
            String assetsDir,
            String assetIndex,
            String nativesDir,
            String classpath,
            String libraryDir,
            String hostOs,
            String hostArch,
            String playerName,
            String playerUuid,
            String accessToken);

    private static String minecraftArch() {
        String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "";
        switch (abi) {
            case "arm64-v8a": return "aarch64";
            case "armeabi-v7a": return "arm";
            case "x86": return "x86";
            case "x86_64": return "x86_64";
            default: return null;
        }
    }

    private static native String nativeBackendInfo();

    private static native String nativeBuildJvmArgs(
            int totalRamMb,
            int availableRamMb,
            boolean lowRamDevice,
            int javaMajor);

    private static native String nativeInspectVersionMetadata(
            String metadataJson,
            String hostOs,
            String hostArch);
}
