package site.nexusclient.guestprobe;

import java.io.FileOutputStream;

public final class GuestJvmProbe {
    private GuestJvmProbe() {}

    public static void main(String[] args) {
        if (args == null || args.length != 1 || args[0] == null || args[0].isEmpty()) {
            throw new IllegalArgumentException("Expected one marker-file path.");
        }
        try (FileOutputStream output = new FileOutputStream(args[0], false)) {
            output.write("NEXUS_GUEST_JVM_OK".getBytes("UTF-8"));
            output.getFD().sync();
        } catch (Exception error) {
            throw new RuntimeException("Guest JVM probe could not write its completion marker.", error);
        }
    }
}
