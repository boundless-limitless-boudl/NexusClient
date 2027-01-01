package site.nexusclient;

/**
 * Owns the secondary Android OpenJDK VM used to run Minecraft Java Edition.
 *
 * The guest JVM is intentionally one-shot per Android app process. HotSpot
 * cannot be safely unloaded and recreated as though it were a subprocess.
 */
public final class NexusJvmHost {
    private static final boolean AVAILABLE;

    static {
        boolean loaded;
        try {
            System.loadLibrary("nexus_runtime");
            loaded = true;
        } catch (UnsatisfiedLinkError error) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private NexusJvmHost() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static String status() {
        if (!AVAILABLE) {
            return "{\"state\":\"unavailable\",\"message\":\"Underskye JVM host native library is not packaged.\"}";
        }
        try {
            return nativeStatus();
        } catch (RuntimeException error) {
            return "{\"state\":\"error\",\"message\":\"Could not query guest JVM status.\"}";
        }
    }

    /**
     * Starts one guest JVM asynchronously. Callers must validate the complete
     * Android renderer/native-library stack before invoking this method.
     *
     * @param javaHome extracted Android OpenJDK image root
     * @param jvmLibrary absolute path to the matching libjvm.so
     * @param classpath absolute, platform-separated Minecraft classpath
     * @param nativeLibraryDirectory directory containing Android-compatible natives
     * @param gameDirectory private Minecraft working directory
     * @param temporaryDirectory private temporary directory
     * @param mainClass official main class from version metadata
     * @param gameArguments resolved Mojang game arguments
     * @param vmArguments validated JVM options (do not include -cp or classpath flags)
     */
    public static String start(
            String javaHome,
            String jvmLibrary,
            String classpath,
            String nativeLibraryDirectory,
            String gameDirectory,
            String temporaryDirectory,
            String mainClass,
            String[] gameArguments,
            String[] vmArguments) {
        if (!AVAILABLE) {
            return "{\"ok\":false,\"state\":\"unavailable\",\"message\":\"Underskye JVM host is not available in this build.\"}";
        }
        if (gameArguments == null || vmArguments == null) {
            return "{\"ok\":false,\"state\":\"rejected\",\"message\":\"Launch arguments are missing.\"}";
        }
        return nativeStart(
                javaHome,
                jvmLibrary,
                classpath,
                nativeLibraryDirectory,
                gameDirectory,
                temporaryDirectory,
                mainClass,
                gameArguments,
                vmArguments);
    }

    private static native String nativeStart(
            String javaHome,
            String jvmLibrary,
            String classpath,
            String nativeLibraryDirectory,
            String gameDirectory,
            String temporaryDirectory,
            String mainClass,
            String[] gameArguments,
            String[] vmArguments);

    private static native String nativeStatus();
}
