# NexusClient

NexusClient is an independent Android launcher project. It is not a fork or rebrand of another launcher.

## Architecture

- **Android application:** Nexus Glass interface, settings, downloads, runtime installation, and Android lifecycle.
- **Nexus Rust backend:** An independently developed JNI library. The current native layer exposes backend status, Java-runtime selection rules, and a conservative memory-aware JVM argument profile.
- **Minecraft execution:** Minecraft Java Edition itself remains Java. Rust is intended to own version resolution, verified file preparation, classpath/native setup, JVM startup, and process lifecycle. The actual game launch path is not implemented yet.
- **Graphics:** A separate Android-compatible renderer and native-window/input bridge are still required. A Java runtime alone cannot render Minecraft on Android. Renderer selection must account for GPU/API capabilities and driver behavior.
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

## Performance goals

The first target is a stable vanilla baseline: bounded heap sizing, low-allocation launcher-side work, verified/cached game files, a renderer matched to device capabilities, frame pacing, lifecycle-safe surface handling, and thermal soak testing. JVM flags alone cannot guarantee higher FPS.

## Build checks

The Android CI workflow validates the UI, tests the Rust backend, cross-compiles all four Android ABIs, verifies the native libraries are packaged in the APK, and builds the debug APK.

## Licensing and trademarks

A project license has not yet been selected. Until one is added, all rights are reserved by default. Minecraft is a trademark of Mojang AB. NexusClient is an independent community project and is not affiliated with or endorsed by Mojang or Microsoft.

## Android release signing

Debug builds continue to use Android's debug signing configuration. Release builds are signed only when all four CI environment variables are provided:

- `NEXUS_KEYSTORE_BASE64`: the release keystore file encoded as Base64.
- `NEXUS_KEYSTORE_PASSWORD`: the keystore password.
- `NEXUS_KEY_ALIAS`: the signing key alias.
- `NEXUS_KEY_PASSWORD`: the signing key password.

Add these as GitHub Actions repository secrets under **Settings → Secrets and variables → Actions**. Never commit the keystore, passwords, or encoded keystore data to the repository, and never paste them into chat or issue comments.

To build a signed release, run **Actions → Build signed NexusClient release APK → Run workflow** after all four secrets have been configured. The workflow verifies the APK signature and checks that all four Rust ABI libraries are packaged before uploading the release artifact. If a secret is missing, the workflow stops before building.

Keep a secure offline backup of the keystore and its passwords. Android app updates must be signed with the same signing identity; losing the keystore can prevent updates from installing over an existing release.
