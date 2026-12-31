# NexusClient

NexusClient is an independent Android Minecraft launcher project.

The project is being developed as its own application and codebase. It is not a fork, rebrand, or derivative of OrityRust Launcher or Starling.

## Architecture

- **Android application:** Own Nexus Glass interface, navigation, account management, settings, downloads, and launcher workflows.
- **Nexus Rust backend:** An independently developed Rust component responsible for game preparation, version and asset management, runtime integration, process lifecycle, and communication with the Android application.
- **Minecraft execution:** The backend will integrate the appropriate Minecraft Java runtime and game files. Rust is the launcher backend/engine layer; this project does not claim that Mojang's Minecraft Java game code is rewritten in Rust.
- **Accounts:** Planned support for Offline, Ely.by, and Microsoft authentication.
- **Discord:** Planned optional Rich Presence and account/community integration.

## Project status

The current `ui-prototype/` directory is a visual prototype only. Its controls are not yet connected to authentication, persistent storage, downloads, the Rust backend, or a working Minecraft launch flow.

No OrityRust or Starling source code is included in this repository.

## Licensing

A project license has not yet been selected. Until one is added, all rights are reserved by default. Do not redistribute or reuse this project's code without permission.

Minecraft is a trademark of Mojang AB. NexusClient is an independent community project and is not affiliated with or endorsed by Mojang or Microsoft.
