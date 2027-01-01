package site.nexusclient;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * End-to-end smoke test for loading the Android OpenJDK runtime from private
 * storage and executing a tiny Java main class in the secondary HotSpot VM.
 */
@RunWith(AndroidJUnit4.class)
public final class GuestJvmHostTest {
    private static final String EXPECTED_JRE_SHA256 =
            "461592a74366f9f9dd0dc1f6bfc44fd266c2df3e54ed1775ab6e51939cbcd267";
    private static final String EXPECTED_MARKER = "NEXUS_GUEST_JVM_OK";

    @Test
    public void guestVmExecutesJavaMainFromExtractedRuntime() throws Exception {
        android.app.Instrumentation instrumentation =
                InstrumentationRegistry.getInstrumentation();
        Context targetContext = instrumentation.getTargetContext();
        Context testContext = instrumentation.getContext();

        File testRoot = new File(
                targetContext.getFilesDir(),
                "nexusclient/jvm-smoke-" + UUID.randomUUID().toString());
        assertTrue("Could not create guest JVM test directory.", testRoot.mkdirs());

        File archive = new File(testRoot, "jre-21-x86_64.tar.xz");
        copyAsset(testContext, "jre-21-x86_64.tar.xz", archive);
        assertEquals("HostCraft JRE archive checksum mismatch.",
                EXPECTED_JRE_SHA256, sha256(archive));

        NexusBridge.extractRuntimeArchive(archive, testRoot);

        File javaHome = new File(testRoot, "java-21-openjdk");
        assertTrue("Extracted Java home is missing.", javaHome.isDirectory());
        assertTrue("Extracted Java launcher is missing.",
                new File(javaHome, "bin/java").isFile());

        File jvmLibrary = NexusBridge.findJvmLibrary(javaHome);
        assertNotNull("Could not locate the Android HotSpot libjvm.so.", jvmLibrary);
        assertTrue("Located JVM library is not a regular file.", jvmLibrary.isFile());

        File probeJar = new File(testRoot, "guest-jvm-probe.jar");
        copyAsset(testContext, "guest-jvm-probe.jar", probeJar);

        File gameDirectory = new File(testRoot, "game");
        File temporaryDirectory = new File(testRoot, "tmp");
        assertTrue("Could not create game directory.", gameDirectory.mkdirs());
        assertTrue("Could not create temporary directory.", temporaryDirectory.mkdirs());

        File marker = new File(testRoot, "guest-jvm-probe.ok");
        String startResult = NexusJvmHost.start(
                javaHome.getAbsolutePath(),
                jvmLibrary.getAbsolutePath(),
                probeJar.getAbsolutePath(),
                new File(javaHome, "lib").getAbsolutePath(),
                gameDirectory.getAbsolutePath(),
                temporaryDirectory.getAbsolutePath(),
                "site.nexusclient.guestprobe.GuestJvmProbe",
                new String[]{marker.getAbsolutePath()},
                new String[]{"-Xms32m", "-Xmx128m"});

        JSONObject start = new JSONObject(startResult);
        assertTrue("Guest JVM startup was rejected: " + startResult,
                start.optBoolean("ok", false));

        long deadline = System.currentTimeMillis() + 90000L;
        String finalState = "starting";
        String lastMessage = "";
        while (System.currentTimeMillis() < deadline) {
            JSONObject status = new JSONObject(NexusJvmHost.status());
            finalState = status.optString("state", "unknown");
            lastMessage = status.optString("message", "");
            if ("finished".equals(finalState)) break;
            if ("failed".equals(finalState) || "error".equals(finalState)
                    || "unavailable".equals(finalState)) {
                fail("Guest JVM failed: " + lastMessage);
            }
            Thread.sleep(250L);
        }

        assertEquals("Guest JVM did not finish in time. Last status: " + lastMessage,
                "finished", finalState);
        assertTrue("Guest Java main did not create its marker file.", marker.isFile());
        String markerText = new String(readAll(marker), "UTF-8");
        assertEquals("Guest Java main returned an unexpected marker.", EXPECTED_MARKER, markerText);
    }

    private static void copyAsset(Context context, String name, File destination) throws Exception {
        File parent = destination.getParentFile();
        assertNotNull("Asset destination has no parent.", parent);
        assertTrue("Could not create asset destination directory.",
                parent.isDirectory() || parent.mkdirs());
        try (InputStream input = context.getAssets().open(name);
             FileOutputStream output = new FileOutputStream(destination, false)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            output.getFD().sync();
        }
    }

    private static byte[] readAll(File file) throws Exception {
        try (InputStream input = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toByteArray();
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
