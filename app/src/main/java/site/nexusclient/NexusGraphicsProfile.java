package site.nexusclient;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.view.Display;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Read-only device capability probe. It does not create a game renderer or
 * claim Vulkan compatibility; it collects the data a future renderer selector
 * can use to choose and validate a backend.
 */
public final class NexusGraphicsProfile {
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;

    private NexusGraphicsProfile() {}

    public static String collect(Context context) {
        JSONObject profile = new JSONObject();
        if (context == null) return "{\"error\":\"Android context unavailable\"}";

        try {
            profile.put("manufacturer", Build.MANUFACTURER);
            profile.put("model", Build.MODEL);
            profile.put("device", Build.DEVICE);
            profile.put("androidApi", Build.VERSION.SDK_INT);
            profile.put("abis", new JSONArray(Build.SUPPORTED_ABIS));

            ActivityManager activityManager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (activityManager != null) {
                ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
                activityManager.getMemoryInfo(memory);
                profile.put("totalRamMb", memory.totalMem / (1024L * 1024L));
                profile.put("availableRamMb", memory.availMem / (1024L * 1024L));
                profile.put("lowRamDevice", activityManager.isLowRamDevice());
            }

            PackageManager packageManager = context.getPackageManager();
            profile.put("vulkanFeatureLevel", featureVersion(
                    packageManager, PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL));
            profile.put("vulkanFeatureVersion", featureVersion(
                    packageManager, PackageManager.FEATURE_VULKAN_HARDWARE_VERSION));
            profile.put("vulkanDriverEnumerated", false);

            WindowManager windowManager =
                    (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (windowManager != null) {
                Display display = windowManager.getDefaultDisplay();
                if (display != null) profile.put("displayRefreshRateHz", display.getRefreshRate());
            }

            profile.put("eglGles", probeEgl());
        } catch (Exception error) {
            try {
                profile.put("probeError", error.getClass().getSimpleName()
                        + ": " + safeMessage(error));
            } catch (Exception ignored) {
                return "{\"error\":\"Graphics profile could not be serialized\"}";
            }
        }
        return profile.toString();
    }

    private static int featureVersion(PackageManager manager, String featureName) {
        if (manager == null || featureName == null) return 0;
        try {
            FeatureInfo[] features = manager.getSystemAvailableFeatures();
            if (features == null) return 0;
            for (FeatureInfo feature : features) {
                if (feature != null && featureName.equals(feature.name)) {
                    return feature.version;
                }
            }
        } catch (RuntimeException ignored) {
            // A vendor PackageManager failure should not prevent launcher startup.
        }
        return 0;
    }

    private static JSONObject probeEgl() {
        JSONObject result = new JSONObject();
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        boolean initialized = false;

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == null || display == EGL14.EGL_NO_DISPLAY) {
                result.put("available", false);
                result.put("error", "EGL display unavailable");
                return result;
            }

            int[] eglVersion = new int[2];
            initialized = EGL14.eglInitialize(display, eglVersion, 0, eglVersion, 1);
            if (!initialized) {
                result.put("available", false);
                result.put("error", "eglInitialize failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
                return result;
            }

            EGLConfig config = null;
            int clientVersion = 0;
            int lastEglError = EGL14.EGL_SUCCESS;
            // A driver may advertise an ES3-capable config but still fail to
            // create an ES3 context. Try ES2 before declaring GLES unavailable.
            for (int candidateVersion : new int[]{3, 2}) {
                int renderableType = candidateVersion == 3
                        ? EGL_OPENGL_ES3_BIT_KHR : EGL14.EGL_OPENGL_ES2_BIT;
                EGLConfig candidateConfig = chooseConfig(display, renderableType);
                if (candidateConfig == null) continue;

                int[] contextAttributes = {
                        EGL14.EGL_CONTEXT_CLIENT_VERSION, candidateVersion,
                        EGL14.EGL_NONE
                };
                EGLContext candidateContext = EGL14.eglCreateContext(
                        display, candidateConfig, EGL14.EGL_NO_CONTEXT,
                        contextAttributes, 0);
                if (candidateContext != null
                        && candidateContext != EGL14.EGL_NO_CONTEXT) {
                    config = candidateConfig;
                    eglContext = candidateContext;
                    clientVersion = candidateVersion;
                    break;
                }
                lastEglError = EGL14.eglGetError();
            }
            if (config == null || eglContext == null
                    || eglContext == EGL14.EGL_NO_CONTEXT) {
                result.put("available", false);
                result.put("error", "No usable GLES context; last EGL error: 0x"
                        + Integer.toHexString(lastEglError));
                return result;
            }

            int[] surfaceAttributes = {
                    EGL14.EGL_WIDTH, 1,
                    EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE
            };
            surface = EGL14.eglCreatePbufferSurface(
                    display, config, surfaceAttributes, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                result.put("available", false);
                result.put("error", "eglCreatePbufferSurface failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
                return result;
            }

            if (!EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
                result.put("available", false);
                result.put("error", "eglMakeCurrent failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
                return result;
            }

            result.put("available", true);
            result.put("eglMajor", eglVersion[0]);
            result.put("eglMinor", eglVersion[1]);
            result.put("glesContextVersion", clientVersion);
            result.put("vendor", safeGlString(GLES20.GL_VENDOR));
            result.put("renderer", safeGlString(GLES20.GL_RENDERER));
            result.put("version", safeGlString(GLES20.GL_VERSION));

            int[] maxTextureSize = new int[1];
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTextureSize, 0);
            result.put("maxTextureSize", maxTextureSize[0]);

            String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            result.put("extensions", new JSONObject()
                    .put("anisotropicFiltering", hasExtension(extensions, "GL_EXT_texture_filter_anisotropic"))
                    .put("disjointTimerQuery", hasExtension(extensions, "GL_EXT_disjoint_timer_query"))
                    .put("multisampledRenderToTexture", hasExtension(extensions, "GL_EXT_multisampled_render_to_texture"))
                    .put("vertexArrayObject", hasExtension(extensions, "GL_OES_vertex_array_object"))
                    .put("s3tcCompression", hasExtension(extensions, "GL_EXT_texture_compression_s3tc")));
        } catch (Exception error) {
            try {
                result.put("available", false);
                result.put("error", error.getClass().getSimpleName()
                        + ": " + safeMessage(error));
            } catch (Exception ignored) {
                // Return the partial profile gathered so far.
            }
        } finally {
            if (initialized && display != null && display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, surface);
                }
                if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, eglContext);
                }
                EGL14.eglTerminate(display);
            }
        }
        return result;
    }

    private static EGLConfig chooseConfig(EGLDisplay display, int renderableType) {
        // Some Android drivers expose pbuffer configs without an alpha channel.
        // Fall back to RGB888 and then RGB565 rather than rejecting the GPU.
        int[][] colorSizes = {
                {8, 8, 8, 8},
                {8, 8, 8, 0},
                {5, 6, 5, 0}
        };
        for (int[] sizes : colorSizes) {
            int[] attributes = {
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, renderableType,
                    EGL14.EGL_RED_SIZE, sizes[0],
                    EGL14.EGL_GREEN_SIZE, sizes[1],
                    EGL14.EGL_BLUE_SIZE, sizes[2],
                    EGL14.EGL_ALPHA_SIZE, sizes[3],
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (EGL14.eglChooseConfig(display, attributes, 0,
                    configs, 0, configs.length, count, 0) && count[0] > 0) {
                return configs[0];
            }
        }
        return null;
    }

    private static String safeGlString(int name) {
        String value = GLES20.glGetString(name);
        return value == null ? "" : value;
    }

    private static boolean hasExtension(String extensions, String wanted) {
        if (extensions == null || wanted == null || wanted.isEmpty()) return false;
        String padded = " " + extensions + " ";
        return padded.contains(" " + wanted + " ");
    }

    private static String safeMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return "Unknown graphics probe error";
        return message.length() > 160 ? message.substring(0, 160) : message;
    }
}
