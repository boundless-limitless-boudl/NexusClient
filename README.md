# Underskye Launcher

Underskye Launcher is an independent Android launcher project. It is not a fork or rebrand of another launcher.

## Architecture

- **Android application:** Underskye Glass interface, settings, downloads, runtime installation, and Android lifecycle.
- **Underskye Rust backend:** An independently developed JNI library for strict Mojang metadata resolution, verified install planning, launch-argument construction, and conservative memory-aware JVM recommendations.
- **Minecraft execution:** Minecraft Java Edition itself remains Java. Rust owns metadata resolution and launch planning. An Android NDK guest-JVM host now provides a separate, one-shot `JNI_CreateJavaVM` integration layer, but it is not yet connected to the PLAY action or validated on physical devices.
- **Graphics:** The Android LWJGL/GLFW compatibility layer, native-window/surface lifecycle, input bridge, audio path, and Minecraft-compatible OpenGL rendering path are not implemented yet. The JVM host alone cannot display or play Minecraft. Renderer selection must account for GPU/API capabilities and driver behavior.
- **Accounts:** Offline, Ely.by, and Microsoft authentication remain planned integrations.

## Current implementation status

- The launcher UI prototype is packaged into the Android app.
- The Android bridge downloads metadata and files from an explicit HTTPS host allowlist and verifies downloaded client files by SHA-1.
- Java runtime archives are selected by exact version and process ABI, checked against the GitHub release SHA-256 digest, and extracted with path containment checks.
- The Rust native library is built for Android ARM64, ARM32, x86, and x86_64 in CI, then packaged into the APK.
- The Rust memory profile is advisory only. It is not yet passed to a running Minecraft JVM.
- The profile intentionally does not force a garbage collector or pause-time target across every JRE. HotSpot defaults remain in control until sustained device benchmarks justify per-runtime tuning.
- The Android GPU probe can report EGL/OpenGL ES vendor, renderer, version, selected extensions, Android-advertised Vulkan feature levels, memory headroom, and display refresh rate. Vulkan device/extension enumeration and renderer selection are not implemented yet.
- The UI can browse Minecraft versions and download the official client JAR, but a complete vanilla installation and launch pipeline is still pending.
- No FPS target is claimed until the renderer and game have been tested on physical devices over sustained sessions.


## Guest JVM host milestone (not yet game-playable)

- The Android NDK builds `libnexus_runtime.so` for ARM64, ARM32, x86, and x86_64. The library validates paths and arguments, loads an extracted Android HotSpot `libjvm.so`, resolves `JNI_CreateJavaVM`, and invokes a Java main entry point on a dedicated native thread.
- The guest VM is deliberately one-shot per Android app process. HotSpot must not be treated like a restartable child process; a new game session currently requires restarting the app process.
- The host has not been exercised on the user's physical Android device yet. CI compilation does not prove that the vendor linker, the selected JRE, or `JNI_CreateJavaVM` will initialize successfully on every Android build.
- The JVM host is not wired to the PLAY button. Minecraft cannot be launched yet because the Android LWJGL/GLFW libraries and compatible window, EGL/OpenGL, input, and audio integration are still missing. Desktop native classifiers are not valid substitutes for Android binaries.
- Do not interpret a successful APK build or Java runtime installation as proof that Minecraft is playable. The first playability milestone requires a real Android render surface and input loop, followed by a sustained in-game test on physical hardware.

## Performance goals

The first target is a stable vanilla baseline: bounded heap sizing, low-allocation launcher-side work, verified/cached game files, a renderer matched to device capabilities, frame pacing, lifecycle-safe surface handling, and thermal soak testing. JVM flags alone cannot guarantee higher FPS.

## Build checks

The Android CI workflow validates the UI, tests the Rust backend, cross-compiles the Rust and guest-JVM native libraries for all four Android ABIs, verifies that both libraries are packaged in the APK, and builds the debug APK.

## Licensing and trademarks

A project license has not yet been selected. Until one is added, all rights are reserved by default. Minecraft is a trademark of Mojang AB. Underskye Launcher is an independent community project and is not affiliated with or endorsed by Mojang or Microsoft.

## Android release signing

Debug builds continue to use Android's debug signing configuration. Release builds are signed only when all four CI environment variables are provided:

- `NEXUS_KEYSTORE_BASE64`: the release keystore file encoded as Base64.
- `NEXUS_KEYSTORE_PASSWORD`: the keystore password.
- `NEXUS_KEY_ALIAS`: the signing key alias.
- `NEXUS_KEY_PASSWORD`: the signing key password.

Add these as GitHub Actions repository secrets under **Settings → Secrets and variables → Actions**. Never commit the keystore, passwords, or encoded keystore data to the repository, and never paste them into chat or issue comments.

To build a signed release, run **Actions → Build signed Underskye Launcher release APK → Run workflow** after all four secrets have been configured. The workflow verifies the APK signature and checks that all four Rust ABI libraries are packaged before uploading the release artifact. If a secret is missing, the workflow stops before building.

Keep a secure offline backup of the keystore and its passwords. Android app updates must be signed with the same signing identity; losing the keystore can prevent updates from installing over an existing release.
