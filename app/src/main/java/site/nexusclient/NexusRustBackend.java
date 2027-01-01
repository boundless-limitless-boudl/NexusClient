package site.nexusclient;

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

    private static native String nativeBackendInfo();
}
