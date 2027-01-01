(() => {
  "use strict";

  const MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
  const $ = (id) => document.getElementById(id);
  const state = {
    manifest: null,
    selectedVersion: null,
    selectedLoader: null,
    loaderResults: {},
    pending: new Map(),
    requestNumber: 0,
    downloadProgress: null
  };

  function showMessage(message, kind) {
    const node = $("installer-message");
    if (!node) return;
    node.textContent = message;
    node.className = "installer-message" + (kind ? " " + kind : "");
    node.hidden = false;
  }

  function hideMessage() {
    const node = $("installer-message");
    if (node) node.hidden = true;
  }

  function nextRequestId() {
    state.requestNumber += 1;
    return "nx-" + Date.now() + "-" + state.requestNumber;
  }

  window.NexusNative = {
    onRequestResult(id, success, payload, error) {
      const item = state.pending.get(id);
      if (!item) return;
      state.pending.delete(id);
      if (success) item.resolve(payload);
      else item.reject(new Error(error || "Request failed."));
    },
    onDownloadProgress(id, received, total) {
      const item = state.pending.get(id);
      if (!item || !item.progress) return;
      item.progress(received, total);
    }
  };

  function requestText(url, progress) {
    return new Promise((resolve, reject) => {
      const id = nextRequestId();
      state.pending.set(id, { resolve, reject, progress: progress || null });
      try {
        if (window.NexusBridge && typeof window.NexusBridge.fetchText === "function" && !progress) {
          window.NexusBridge.fetchText(url, id);
          return;
        }
        if (window.NexusBridge && typeof window.NexusBridge.fetchText === "function" && progress) {
          window.NexusBridge.fetchText(url, id);
          return;
        }
        fetch(url, { method: "GET", headers: { "Accept": "application/json, application/xml, */*" } })
          .then((response) => {
            if (!response.ok) throw new Error("HTTP " + response.status);
            return response.text();
          })
          .then(resolve)
          .catch(reject)
          .finally(() => state.pending.delete(id));
      } catch (error) {
        state.pending.delete(id);
        reject(error);
      }
    });
  }

  function nativeRequest(method, args) {
    if (!window.NexusBridge || typeof window.NexusBridge[method] !== "function") {
      return Promise.reject(new Error("This native NexusClient feature is not available in the current build."));
    }
    return new Promise((resolve, reject) => {
      const id = nextRequestId();
      state.pending.set(id, { resolve, reject, progress: null });
      try {
        window.NexusBridge[method](...args, id);
      } catch (error) {
        state.pending.delete(id);
        reject(error);
      }
    });
  }

  function downloadFile(url, path, sha1, progress) {
    if (!window.NexusBridge || typeof window.NexusBridge.downloadFile !== "function") {
      return Promise.reject(new Error("File downloads are available in the Android app build."));
    }
    return new Promise((resolve, reject) => {
      const id = nextRequestId();
      state.pending.set(id, { resolve, reject, progress: progress || null });
      try {
        window.NexusBridge.downloadFile(url, path, sha1, id);
      } catch (error) {
        state.pending.delete(id);
        reject(error);
      }
    });
  }

  async function inspectVanillaMetadata(metadata) {
    const raw = await nativeRequest("inspectVersionMetadata", [JSON.stringify(metadata)]);
    let plan;
    try { plan = JSON.parse(raw); }
    catch (_) { throw new Error("Rust metadata resolver returned invalid JSON."); }
    if (!plan || plan.ok !== true) {
      throw new Error(plan && plan.error ? plan.error : "Rust rejected the Minecraft version metadata.");
    }
    return plan;
  }

  function updateInstallProgress(done, total, label) {
    const count = Math.max(1, total);
    const percent = Math.max(0, Math.min(100, Math.floor(done * 100 / count)));
    $("download-progress-bar").style.width = percent + "%";
    $("download-progress-text").textContent =
      (label || "Preparing vanilla files") + " · " + done.toLocaleString() +
      " / " + total.toLocaleString() + " files";
  }

  async function runLimited(items, limit, worker) {
    let cursor = 0;
    let firstError = null;
    const workerCount = Math.min(Math.max(1, limit), items.length);
    const workers = Array.from({ length: workerCount }, async () => {
      while (!firstError) {
        const index = cursor++;
        if (index >= items.length) return;
        try {
          await worker(items[index], index);
        } catch (error) {
          firstError = error;
          throw error;
        }
      }
    });
    await Promise.all(workers);
  }

  async function buildVanillaInstallTasks(plan, metadata) {
    const versionId = plan.versionId;
    if (versionId !== state.selectedVersion.id) {
      throw new Error("Mojang metadata version ID does not match the selected version.");
    }
    if (state.selectedLoader.id !== "vanilla") {
      throw new Error("Only Vanilla installation is wired to the independent Rust resolver right now.");
    }
    if (!plan.client || !plan.assetIndex || !Array.isArray(plan.libraries)
        || !Array.isArray(plan.skippedDesktopNativeLibraries)) {
      throw new Error("Rust returned an incomplete vanilla install plan.");
    }

    await nativeRequest("writeText", [
      "versions/" + versionId + "/" + versionId + ".json",
      JSON.stringify(metadata)
    ]);
    await nativeRequest("writeText", [
      "versions/" + versionId + "/nexus-plan.json",
      JSON.stringify(plan)
    ]);

    const tasks = [
      {
        label: "Minecraft client",
        url: plan.client.url,
        path: plan.client.path,
        sha1: plan.client.sha1
      },
      {
        label: "Asset index",
        url: plan.assetIndex.url,
        path: plan.assetIndex.path,
        sha1: plan.assetIndex.sha1
      }
    ];

    plan.libraries.forEach((library) => {
      if (!library || typeof library.url !== "string"
          || typeof library.path !== "string"
          || !/^[0-9a-f]{40}$/i.test(library.sha1 || "")) {
        throw new Error("Rust returned an invalid library artifact entry.");
      }
      tasks.push({
        label: "Library",
        url: library.url,
        path: library.path,
        sha1: library.sha1
      });
    });

    if (tasks.length > 2050) throw new Error("Vanilla metadata contains too many download tasks.");
    let completed = 0;
    updateInstallProgress(completed, tasks.length, "Downloading client, index and libraries");
    await runLimited(tasks, 3, async (task) => {
      await downloadFile(task.url, task.path, task.sha1);
      completed += 1;
      updateInstallProgress(completed, tasks.length, "Downloading client, index and libraries");
    });

    const assetIndexText = await nativeRequest("readText", [plan.assetIndex.path]);
    let assetIndex;
    try { assetIndex = JSON.parse(assetIndexText); }
    catch (_) { throw new Error("The verified asset index contains invalid JSON."); }
    const objects = assetIndex && assetIndex.objects;
    if (!objects || typeof objects !== "object" || Array.isArray(objects)) {
      throw new Error("The verified asset index has no valid objects map.");
    }
    if (assetIndex.virtual === true || assetIndex.map_to_resources === true) {
      throw new Error("This legacy asset index requires virtual resource mapping, which is not implemented yet.");
    }

    const assetEntries = Object.entries(objects);
    if (assetEntries.length > 50000) {
      throw new Error("The asset index contains an unexpectedly large number of objects.");
    }

    let totalAssetBytes = 0;
    const uniqueAssets = new Map();
    assetEntries.forEach(([logicalName, entry]) => {
      const hash = entry && entry.hash;
      const size = entry && entry.size;
      if (!/^[0-9a-f]{40}$/i.test(hash || "")
          || !Number.isSafeInteger(size) || size < 0 || size > 512 * 1024 * 1024) {
        throw new Error("The asset index contains an invalid object entry: " + logicalName);
      }
      const normalizedHash = hash.toLowerCase();
      if (uniqueAssets.has(normalizedHash)) {
        if (uniqueAssets.get(normalizedHash) !== size) {
          throw new Error("The asset index assigns conflicting sizes to one SHA-1 object.");
        }
        return;
      }
      totalAssetBytes += size;
      if (!Number.isSafeInteger(totalAssetBytes) || totalAssetBytes > 4 * 1024 * 1024 * 1024) {
        throw new Error("The total asset download size exceeds the safety limit.");
      }
      uniqueAssets.set(normalizedHash, size);
    });

    const assetTasks = Array.from(uniqueAssets, ([normalizedHash]) => {
      const prefix = normalizedHash.slice(0, 2);
      return {
        url: "https://resources.download.minecraft.net/" + prefix + "/" + normalizedHash,
        path: "assets/objects/" + prefix + "/" + normalizedHash,
        sha1: normalizedHash
      };
    });

    const allTasks = assetTasks;
    const allTaskCount = completed + allTasks.length;
    updateInstallProgress(completed, allTaskCount, "Downloading Minecraft assets");
    await runLimited(allTasks, 3, async (task) => {
      await downloadFile(task.url, task.path, task.sha1);
      completed += 1;
      updateInstallProgress(completed, allTaskCount, "Downloading Minecraft assets");
    });

    return {
      versionId,
      clientPath: plan.client.path,
      assetIndexPath: plan.assetIndex.path,
      libraryCount: plan.libraries.length,
      assetCount: assetTasks.length,
      skippedDesktopNativeLibraries: plan.skippedDesktopNativeLibraries
    };
  }

  async function requestJson(url) {
    const text = await requestText(url);
    try { return JSON.parse(text); }
    catch (_) { throw new Error("The metadata server returned invalid JSON."); }
  }

  function getManifest() {
    if (state.manifest) return Promise.resolve(state.manifest);
    try {
      const cached = JSON.parse(localStorage.getItem("nexus.manifest.cache") || "null");
      if (cached && cached.savedAt && Date.now() - cached.savedAt < 6 * 60 * 60 * 1000
          && cached.data && Array.isArray(cached.data.versions)) {
        state.manifest = cached.data;
        return Promise.resolve(state.manifest);
      }
    } catch (_) {}
    return requestJson(MANIFEST_URL).then((data) => {
      if (!data || !Array.isArray(data.versions) || !data.latest) {
        throw new Error("Mojang's version manifest has an unexpected format.");
      }
      state.manifest = data;
      try {
        localStorage.setItem("nexus.manifest.cache", JSON.stringify({ savedAt: Date.now(), data }));
      } catch (_) {}
      return data;
    });
  }

  function prettyDate(value) {
    if (!value) return "Release date unavailable";
    const date = new Date(value);
    return Number.isNaN(date.getTime()) ? "Release date unavailable" :
      date.toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" });
  }

  function versionLabel(version) {
    return version.type === "release" ? "Release" :
      version.type === "snapshot" ? "Snapshot" :
      version.type === "old_beta" ? "Old Beta" :
      version.type === "old_alpha" ? "Old Alpha" : String(version.type || "Other");
  }

  function createElement(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function renderVersions() {
    const list = $("version-list");
    if (!list || !state.manifest) return;
    list.textContent = "";
    const query = ($("version-search").value || "").trim().toLowerCase();
    const filter = $("version-filter").value;
    const versions = state.manifest.versions.filter((version) => {
      const type = version.type || "other";
      const matchesType = filter === "all" ||
        (filter === "old" ? type === "old_beta" || type === "old_alpha" :
          type === filter);
      return matchesType && (!query || version.id.toLowerCase().includes(query));
    }).slice(0, 250);

    $("version-count").textContent = versions.length + " versions shown";
    if (!versions.length) {
      list.appendChild(createElement("div", "installer-empty", "No versions match this filter."));
      return;
    }

    const latestRelease = state.manifest.latest.release;
    const latestSnapshot = state.manifest.latest.snapshot;
    versions.forEach((version) => {
      const card = createElement("button", "version-card");
      card.type = "button";
      card.dataset.versionId = version.id;
      const top = createElement("span", "version-card-top");
      top.appendChild(createElement("strong", "version-id", version.id));
      const badge = createElement("span", "version-badge " + (version.type || "other"), versionLabel(version));
      top.appendChild(badge);
      card.appendChild(top);
      const note = version.id === latestRelease ? "Latest release" :
        version.id === latestSnapshot ? "Latest snapshot" : prettyDate(version.releaseTime);
      card.appendChild(createElement("span", "version-date", note));
      card.addEventListener("click", () => selectVersion(version));
      list.appendChild(card);
    });
  }

  async function loadVersions() {
    $("version-list").textContent = "";
    showMessage("Fetching the official Minecraft Java version list…", "loading");
    try {
      await getManifest();
      hideMessage();
      renderVersions();
    } catch (error) {
      showMessage("Could not load Minecraft versions: " + error.message, "error");
    }
  }

  function showStep(step) {
    $("version-step").hidden = step !== "version";
    $("loader-step").hidden = step !== "loader";
    $("install-step").hidden = step !== "install";
  }

  function selectVersion(version) {
    state.selectedVersion = version;
    state.selectedLoader = null;
    $("chosen-version-title").textContent = "Minecraft " + version.id;
    $("chosen-version-subtitle").textContent = versionLabel(version) + " · " + prettyDate(version.releaseTime);
    showStep("loader");
    loadLoaderCompatibility(version.id);
  }

  function parseMavenVersions(xmlText) {
    const parsed = new DOMParser().parseFromString(xmlText, "application/xml");
    if (parsed.querySelector("parsererror")) throw new Error("Invalid Maven metadata XML.");
    return Array.from(parsed.querySelectorAll("versioning versions version"))
      .map((node) => node.textContent.trim()).filter(Boolean);
  }

  function neoForgeMatches(gameVersion, versions) {
    if (gameVersion === "1.20.1") {
      return versions.filter((value) => value.startsWith("1.20.1-"));
    }
    const parts = gameVersion.match(/^(\d+)\.(\d+)(?:\.(\d+))?/);
    if (!parts) return [];
    const major = Number(parts[1]);
    const minor = Number(parts[2]);
    const patch = Number(parts[3] || 0);
    let prefix;
    if (major === 1) prefix = minor + "." + patch + ".";
    else prefix = major + "." + minor + ".0.";
    return versions.filter((value) => value.startsWith(prefix));
  }

  async function getLoaderResults(gameVersion) {
    const results = {
      vanilla: { supported: true, version: "Official", detail: "Official Minecraft client" },
      rust: { supported: false, version: "Unavailable", detail: "Nexus Rust Engine is not ready yet." },
      fabric: { supported: false, version: "", detail: "Checking Fabric metadata…" },
      forge: { supported: false, version: "", detail: "Checking Forge metadata…" },
      neoforge: { supported: false, version: "", detail: "Checking NeoForge metadata…" },
      quilt: { supported: false, version: "", detail: "Checking Quilt metadata…" }
    };

    const jobs = [
      requestJson("https://meta.fabricmc.net/v2/versions/loader/" + encodeURIComponent(gameVersion))
        .then((data) => {
          const first = Array.isArray(data) ? data[0] : null;
          const ver = first && first.loader && first.loader.version;
          results.fabric = ver
            ? { supported: true, version: ver, detail: "Compatible Fabric loader" }
            : { supported: false, version: "", detail: "Fabric does not list this game version." };
        }).catch(() => { results.fabric.detail = "Could not verify Fabric support."; }),
      requestText("https://meta.quiltmc.org/v3/versions/loader/" + encodeURIComponent(gameVersion))
        .then((text) => {
          const data = JSON.parse(text);
          const first = Array.isArray(data) ? data[0] : null;
          const ver = first && first.loader && first.loader.version;
          results.quilt = ver
            ? { supported: true, version: ver, detail: "Compatible Quilt loader" }
            : { supported: false, version: "", detail: "Quilt does not list this game version." };
        }).catch(() => { results.quilt.detail = "Could not verify Quilt support."; }),
      requestText("https://maven.minecraftforge.net/net/minecraftforge/forge/maven-metadata.xml")
        .then((text) => {
          const matches = parseMavenVersions(text).filter((value) => value.startsWith(gameVersion + "-"));
          results.forge = matches.length
            ? { supported: true, version: matches[matches.length - 1], detail: matches.length + " compatible Forge builds" }
            : { supported: false, version: "", detail: "Forge does not list a build for this version." };
        }).catch(() => { results.forge.detail = "Could not verify Forge support."; }),
      Promise.all([
        requestText("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml").catch(() => ""),
        requestText("https://maven.neoforged.net/releases/net/neoforged/forge/maven-metadata.xml").catch(() => "")
      ]).then((texts) => {
        let combined = [];
        texts.forEach((text) => { if (text) { try { combined = combined.concat(parseMavenVersions(text)); } catch (_) {} } });
        const matches = neoForgeMatches(gameVersion, combined);
        results.neoforge = matches.length
          ? { supported: true, version: matches[matches.length - 1], detail: matches.length + " compatible NeoForge builds" }
          : { supported: false, version: "", detail: "NeoForge does not list a build for this version." };
      }).catch(() => { results.neoforge.detail = "Could not verify NeoForge support."; })
    ];
    await Promise.all(jobs);
    return results;
  }

  function renderLoaders() {
    const grid = $("loader-grid");
    grid.textContent = "";
    const specs = [
      ["vanilla", "Vanilla", "Pure Minecraft Java Edition"],
      ["rust", "Rust", "Nexus Rust Engine"],
      ["fabric", "Fabric", "Lightweight mod loader"],
      ["forge", "Forge", "Forge mod ecosystem"],
      ["neoforge", "NeoForge", "Modern Forge successor"],
      ["quilt", "Quilt", "Community mod loader"]
    ];
    specs.forEach(([id, title, description]) => {
      const result = state.loaderResults[id] || { supported: false, detail: "Checking compatibility…" };
      const card = createElement("button", "loader-card" + (result.supported ? "" : " unavailable"));
      card.type = "button";
      card.disabled = !result.supported;
      card.appendChild(createElement("strong", "loader-name", title));
      card.appendChild(createElement("span", "loader-description", description));
      card.appendChild(createElement("span", "loader-build", result.version || result.detail));
      card.appendChild(createElement("span", "loader-status", result.supported ? "Compatible" : result.detail));
      if (result.supported) {
        card.addEventListener("click", () => selectLoader(id, title, result));
      }
      grid.appendChild(card);
    });
  }

  async function loadLoaderCompatibility(gameVersion) {
    $("loader-grid").textContent = "";
    showMessage("Checking compatible loader versions for Minecraft " + gameVersion + "…", "loading");
    state.loaderResults = {
      vanilla: { supported: true, version: "Official", detail: "Official Minecraft client" },
      rust: { supported: false, version: "Not available", detail: "Nexus Rust Engine is not ready yet." }
    };
    renderLoaders();
    try {
      state.loaderResults = await getLoaderResults(gameVersion);
      hideMessage();
      renderLoaders();
    } catch (error) {
      showMessage("Some loader metadata could not be checked. Unsupported options stay disabled.", "error");
      renderLoaders();
    }
  }

  function selectLoader(id, title, result) {
    state.selectedLoader = { id, title, version: result.version || "Official" };
    $("install-summary").textContent =
      "Minecraft " + state.selectedVersion.id + " · " + title +
      (result.version && result.version !== "Official" ? " " + result.version : "");
    $("install-details").textContent = id === "vanilla"
      ? "Nexus Rust will resolve the official version metadata, then NexusClient will verify the client JAR, Java libraries and asset files. Android graphics and JVM launch are separate steps and are not ready yet."
      : "This loader can be browsed, but its dependency installation and launch integration are not ready. Select Vanilla for the verified file-preparation pipeline.";
    $("download-client-button").disabled = false;
    $("download-progress").hidden = true;
    $("download-result").hidden = true;
    showStep("install");
  }

  async function downloadSelectedClient() {
    const version = state.selectedVersion;
    if (!version || !state.selectedLoader) return;
    const button = $("download-client-button");
    button.disabled = true;
    button.textContent = "Reading official version metadata…";
    $("download-result").hidden = true;
    $("download-result").className = "download-result";
    $("download-progress").hidden = false;
    $("download-progress-bar").style.width = "0%";
    $("download-progress-text").textContent = "Fetching Mojang metadata…";

    try {
      if (state.selectedLoader.id !== "vanilla") {
        throw new Error("Only Vanilla has the complete Rust metadata and verified file-preparation path in this build.");
      }

      const metadata = await requestJson(version.url);
      button.textContent = "Resolving files in Rust…";
      const plan = await inspectVanillaMetadata(metadata);
      if (plan.versionId !== version.id) {
        throw new Error("Version metadata identity mismatch.");
      }
      if (![8, 17, 21, 25].includes(Number(plan.javaRuntime))) {
        throw new Error("Rust selected an unsupported Java runtime.");
      }

      button.textContent = "Preparing Vanilla files…";
      const installed = await buildVanillaInstallTasks(plan, metadata);
      $("download-progress-bar").style.width = "100%";
      $("download-progress-text").textContent = "All listed files passed SHA-1 verification.";
      const nativeWarning = installed.skippedDesktopNativeLibraries.length
        ? " Desktop-native libraries were intentionally not installed for Android."
        : "";
      $("download-result").textContent =
        "Minecraft " + installed.versionId + " file set prepared and verified. Java "
        + plan.javaRuntime + " is required; " + installed.libraryCount + " libraries and "
        + installed.assetCount.toLocaleString() + " assets are ready." + nativeWarning
        + " The game is not playable yet: Android renderer, native-window/input bridge, and JVM_CreateJavaVM launch are still pending.";
      $("download-result").hidden = false;
    } catch (error) {
      $("download-result").textContent = "Installation failed: " + error.message;
      $("download-result").hidden = false;
      $("download-result").className = "download-result error";
    } finally {
      button.disabled = false;
      button.textContent = "Prepare Vanilla files";
    }
  }

  function setupNavigation() {
    const downloadsPage = $("downloads-page");
    const contentGrid = document.querySelector(".content-grid");
    const welcomeRow = document.querySelector(".welcome-row");
    const originalTitle = document.querySelector(".welcome-copy h1").textContent;
    const originalSubtitle = document.querySelector(".welcome-subtitle").textContent;

    document.querySelectorAll('[data-page="downloads"]').forEach((button) => {
      button.addEventListener("click", () => {
        downloadsPage.hidden = false;
        contentGrid.hidden = true;
        welcomeRow.hidden = false;
        document.querySelector(".welcome-copy h1").textContent = "Download Minecraft";
        document.querySelector(".welcome-subtitle").textContent = "Choose a version, then select its loader.";
        showStep("version");
        loadVersions();
      });
    });

    document.querySelectorAll("[data-page]").forEach((button) => {
      button.addEventListener("click", () => {
        if (button.dataset.page !== "downloads") {
          downloadsPage.hidden = true;
          if (button.dataset.page !== "settings") {
            document.querySelector(".welcome-copy h1").textContent = originalTitle;
            document.querySelector(".welcome-subtitle").textContent = originalSubtitle;
          }
        }
      });
    });
  }

  function setupRuntimeIntro() {
    const gate = $("runtime-onboarding");
    if (!gate) return;
    let status = { ready: false, message: "No Android Java runtime is installed." };
    try {
      if (window.NexusBridge && typeof window.NexusBridge.getRuntimeStatus === "function") {
        status = JSON.parse(window.NexusBridge.getRuntimeStatus());
      }
    } catch (_) {}
    $("runtime-onboarding-status").textContent = status.ready
      ? "An Android Java runtime is already detected."
      : "No Android Java runtime is installed. A desktop Java download will not work on Android.";
    $("runtime-onboarding-note").textContent = status.ready
      ? "You can continue to the launcher."
      : "The Android runtime installer is not available in this build yet. Version browsing and client-JAR downloads are available; launching Minecraft still requires the runtime and game engine.";
    try {
      if (localStorage.getItem("nexus.runtime.intro.seen") !== "true") gate.hidden = false;
    } catch (_) {
      gate.hidden = false;
    }
    $("runtime-onboarding-continue").addEventListener("click", () => {
      gate.hidden = true;
      try { localStorage.setItem("nexus.runtime.intro.seen", "true"); } catch (_) {}
    });
  }

  function setupControls() {
    $("version-search").addEventListener("input", renderVersions);
    $("version-filter").addEventListener("change", renderVersions);
    $("refresh-versions").addEventListener("click", () => {
      state.manifest = null;
      try { localStorage.removeItem("nexus.manifest.cache"); } catch (_) {}
      loadVersions();
    });
    $("back-to-versions").addEventListener("click", () => showStep("version"));
    $("back-to-loaders").addEventListener("click", () => {
      showStep("loader");
      if (state.selectedVersion && !Object.keys(state.loaderResults).length) loadLoaderCompatibility(state.selectedVersion.id);
    });
    $("download-client-button").addEventListener("click", downloadSelectedClient);
  }

  document.addEventListener("DOMContentLoaded", () => {
    setupNavigation();
    setupRuntimeIntro();
    setupControls();
  });
})();