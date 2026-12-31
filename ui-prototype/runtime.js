(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const overlay = $("runtime-onboarding");
  const downloadButton = $("runtime-download-button");
  const continueButton = $("runtime-onboarding-continue");
  const statusNode = $("runtime-onboarding-status");
  const noteNode = $("runtime-onboarding-note");
  const progressNode = $("runtime-download-progress");
  const progressBar = $("runtime-download-bar");
  const progressLabel = $("runtime-download-label");
  const settingsState = $("java-runtime-state");
  const settingsButton = $("runtime-settings-download");
  const pending = new Map();
  let activeDownload = false;
  let runtimeReady = false;
  let showReadyPrompt = false;

  const bridgeCallbacks = window.NexusNative || {};
  const previousResult = bridgeCallbacks.onRequestResult;
  const previousProgress = bridgeCallbacks.onDownloadProgress;

  bridgeCallbacks.onRequestResult = (id, success, payload, error) => {
    const request = pending.get(id);
    if (!request) {
      if (typeof previousResult === "function") previousResult(id, success, payload, error);
      return;
    }
    pending.delete(id);
    if (success) request.resolve(payload);
    else request.reject(new Error(error || "Java runtime download failed."));
  };

  bridgeCallbacks.onDownloadProgress = (id, received, total) => {
    const request = pending.get(id);
    if (request && request.progress) request.progress(received, total);
    if (typeof previousProgress === "function") previousProgress(id, received, total);
  };
  window.NexusNative = bridgeCallbacks;

  function parseStatus() {
    if (!window.NexusBridge || typeof window.NexusBridge.getRuntimeStatus !== "function") {
      return { ready: false, abi: "unknown", api: 0, message: "Open NexusClient from the Android APK to install its Java runtime." };
    }
    try { return JSON.parse(window.NexusBridge.getRuntimeStatus()); }
    catch (_) { return { ready: false, abi: "unknown", api: 0, message: "Could not read Android runtime status." }; }
  }

  function setProgress(received, total) {
    progressNode.hidden = false;
    if (total > 0) {
      const percent = Math.max(0, Math.min(100, received / total * 100));
      progressBar.classList.remove("runtime-indeterminate");
      progressBar.style.width = percent.toFixed(1) + "%";
      progressLabel.textContent = Math.floor(percent) + "% · " + formatBytes(received) + " / " + formatBytes(total);
    } else {
      progressBar.style.width = "100%"; progressBar.classList.add("runtime-indeterminate");
      progressLabel.textContent = formatBytes(received) + " downloaded";
    }
  }

  function formatBytes(value) {
    if (!Number.isFinite(value) || value < 0) return "—";
    return value >= 1024 * 1024 ? (value / (1024 * 1024)).toFixed(1) + " MB" :
      (value / 1024).toFixed(0) + " KB";
  }

  function refreshStatus() {
    const info = parseStatus();
    runtimeReady = Boolean(info.ready);
    const supported = info.api >= 29 && info.abi === "arm64-v8a";
    if (runtimeReady) {
      statusNode.textContent = "Java 21 · Installed";
      noteNode.textContent = "Android Java runtime is installed and ready for the launcher engine.";
      downloadButton.hidden = true;
      continueButton.disabled = false;
      if (settingsState) settingsState.textContent = "Java 21 Android runtime installed · " + (info.abi || "unknown");
      if (settingsButton) { settingsButton.textContent = "Java 21 installed"; settingsButton.disabled = true; }
      overlay.hidden = !showReadyPrompt;
      return;
    }

    statusNode.textContent = "Java Runtime Required";
    continueButton.disabled = true;
    downloadButton.hidden = false;
    if (!window.NexusBridge) {
      noteNode.textContent = "Runtime installation works inside the NexusClient Android APK, not a browser preview.";
      downloadButton.disabled = true;
    } else if (info.api < 29) {
      noteNode.textContent = "The available Java 21 runtime requires Android 10 (API 29) or newer. This device reports API " + info.api + ".";
      downloadButton.disabled = true;
    } else if (info.abi !== "arm64-v8a") {
      noteNode.textContent = "This first runtime package supports arm64-v8a only. Detected device ABI: " + info.abi + ".";
      downloadButton.disabled = true;
    } else {
      noteNode.textContent = "Download the Android ARM64 OpenJDK 21 package (about 26 MB). The package is SHA-256 verified before extraction. This runtime build is experimental.";
      downloadButton.disabled = false;
    }
    if (settingsState) settingsState.textContent = info.message + " · " + info.abi + " · Android API " + info.api;
    if (settingsButton) settingsButton.disabled = downloadButton.disabled;
    overlay.hidden = false;
  }

  function downloadRuntime() {
    if (activeDownload) return;
    if (!window.NexusBridge || typeof window.NexusBridge.downloadRuntime !== "function") {
      noteNode.textContent = "The native runtime installer is not available in this build. Install the latest NexusClient APK.";
      return;
    }
    const info = parseStatus();
    if (info.api < 29 || info.abi !== "arm64-v8a") {
      refreshStatus();
      return;
    }

    activeDownload = true;
    downloadButton.disabled = true;
    if (settingsButton) settingsButton.disabled = true;
    statusNode.textContent = "Downloading and verifying Java 21…";
    noteNode.textContent = "Keep NexusClient open while the runtime downloads and extracts.";
    progressNode.hidden = false;
    progressBar.style.width = "0%";
    progressLabel.textContent = "Connecting to runtime release…";

    const id = "runtime-" + Date.now() + "-" + Math.random().toString(36).slice(2, 8);
    pending.set(id, {
      resolve: () => {
        activeDownload = false;
        progressNode.hidden = true;
        showReadyPrompt = true;
        refreshStatus();
      },
      reject: (error) => {
        activeDownload = false;
        statusNode.textContent = "Runtime installation failed";
        noteNode.textContent = error.message + " You can retry the download.";
        downloadButton.disabled = false;
        if (settingsButton) settingsButton.disabled = false;
        progressNode.hidden = true;
      },
      progress: setProgress
    });
    try { window.NexusBridge.downloadRuntime(id); }
    catch (error) {
      const request = pending.get(id);
      pending.delete(id);
      if (request) request.reject(error);
    }
  }

  if (downloadButton) downloadButton.addEventListener("click", downloadRuntime);
  if (settingsButton) settingsButton.addEventListener("click", downloadRuntime);
  if (continueButton) continueButton.addEventListener("click", () => {
    if (runtimeReady) { showReadyPrompt = false; overlay.hidden = true; }
  });

  refreshStatus();
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && !activeDownload) refreshStatus();
  });
})();