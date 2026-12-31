# NexusClient UI Prototype

This folder contains the first visual implementation of the Nexus- dashboard based on the supplied reference image.

## Open the preview

Open `index.html` in a modern browser. No package manager or external dependencies are required.

## Included in this pass

- Dark monochrome glass dashboard
- Left navigation rail and account controls
- Profile and game-version dropdowns
- Featured Minecraft version card and Rust/JVM runtime selector
- Profiler panel with sample-only charts
- Downloads, Settings and File Manager action cards
- Account method UI for Offline, Ely.by and Microsoft
- Responsive landscape, tablet and phone layouts

## Scope and limitations

This is **UI phase 1**. Buttons and menus provide preview interactions, but they do not authenticate accounts, download game files, persist settings, collect real playtime, or launch Minecraft. The profiler values are illustrative sample data. Provider authentication and game actions must be connected to the Rust engine in later phases.

The implementation is a standalone UI prototype in NexusClient's own repository. It does not import OrityRust source code.
