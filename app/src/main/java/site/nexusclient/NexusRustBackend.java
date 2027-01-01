package site.nexusclient;

import android.app.ActivityManager;
import android.content.Context;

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

    private static native String nativeBackendInfo();

    private static native String nativeBuildJvmArgs(
            int totalRamMb,
            int availableRamMb,
            boolean lowRamDevice,
            int javaMajor);
}
