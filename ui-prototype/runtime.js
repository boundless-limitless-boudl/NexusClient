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
  const versionSelect = $("java-runtime");
  const pending = new Map();
  let activeDownload = false;
  let runtimeReady = false;
  let showReadyPrompt = false;
  let installedVersions = [];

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
      return { ready: false, installed: [], abi: "unknown", api: 0, message: "Open NexusClient from the Android APK to install Java." };
    }
    try { return JSON.parse(window.NexusBridge.getRuntimeStatus()); }
    catch (_) { return { ready: false, installed: [], abi: "unknown", api: 0, message: "Could not read Android runtime status." }; }
  }

  function selectedVersion() { return versionSelect ? versionSelect.value : "21"; }

  function setProgress(received, total) {
    progressNode.hidden = false;
    if (total > 0) {
      const percent = Math.max(0, Math.min(100, received / total * 100));
      progressBar.classList.remove("runtime-indeterminate");
      progressBar.style.width = percent.toFixed(1) + "%";
      progressLabel.textContent = Math.floor(percent) + "% · " + formatBytes(received) + " / " + formatBytes(total);
    } else {
      progressBar.style.width = "100%";
      progressBar.classList.add("runtime-indeterminate");
      progressLabel.textContent = formatBytes(received) + " downloaded";
    }
  }

  function formatBytes(value) {
    if (!Number.isFinite(value) || value < 0) return "—";
    return value >= 1024 * 1024 ? (value / (1024 * 1024)).toFixed(1) + " MB" : (value / 1024).toFixed(0) + " KB";
  }

  function refreshStatus() {
    const info = parseStatus();
    installedVersions = Array.isArray(info.installed) ? info.installed.map(String) : [];
    runtimeReady = installedVersions.length > 0;
    const version = selectedVersion();
    const selectedInstalled = installedVersions.includes(version);
    const supported = ["aarch64", "arm", "x86", "x86_64"].includes(info.abi);

    if (runtimeReady) {
      statusNode.textContent = "Java runtimes installed: " + installedVersions.join(", ");
      noteNode.textContent = "Device architecture: " + info.abi + ". Download other Java versions anytime from Settings → Java.";
      continueButton.disabled = false;
      downloadButton.hidden = selectedInstalled;
      if (settingsState) settingsState.textContent = "Installed: Java " + installedVersions.join(", Java ") + " · " + info.abi;
      if (settingsButton) {
        settingsButton.textContent = selectedInstalled ? "Java " + version + " installed" : "Download Java " + version;
        settingsButton.disabled = activeDownload || selectedInstalled;
      }
      overlay.hidden = !showReadyPrompt;
    } else {
      statusNode.textContent = "Java Runtime Required";
      continueButton.disabled = true;
      downloadButton.hidden = false;
      if (!window.NexusBridge) {
        noteNode.textContent = "Runtime installation works inside the NexusClient Android APK, not a browser preview.";
        downloadButton.disabled = true;
      } else if (!supported) {
        noteNode.textContent = "No Java package is published for this device ABI (" + info.abi + ").";
        downloadButton.disabled = true;
      } else {
        noteNode.textContent = "Download Java " + version + " for " + info.abi + ". Nexus supports Java 8, 17, 21 and 25 where a matching build is published.";
        downloadButton.disabled = activeDownload;
      }
      if (settingsState) settingsState.textContent = info.message + " · " + info.abi + " · Android API " + info.api;
      if (settingsButton) {
        settingsButton.textContent = "Download Java " + version;
        settingsButton.disabled = activeDownload || !supported;
      }
      overlay.hidden = false;
    }
    if (downloadButton) downloadButton.textContent = selectedInstalled ? "Java " + version + " already installed" : "Download Java " + version;
  }

  function downloadRuntime() {
    if (activeDownload) return;
    if (!window.NexusBridge || typeof window.NexusBridge.downloadRuntime !== "function") {
      noteNode.textContent = "The native runtime installer is not available in this build. Install the latest NexusClient APK.";
      return;
    }
    const version = selectedVersion();
    const info = parseStatus();
    if (!["8", "17", "21", "25"].includes(version) || !["aarch64", "arm", "x86", "x86_64"].includes(info.abi)) {
      refreshStatus();
      return;
    }
    if (installedVersions.includes(version)) { refreshStatus(); return; }

    const hadRuntimeBefore = runtimeReady;
    activeDownload = true;
    overlay.hidden = false;
    downloadButton.disabled = true;
    if (settingsButton) settingsButton.disabled = true;
    statusNode.textContent = "Downloading and verifying Java " + version + "…";
    noteNode.textContent = "Matching Android runtime for " + info.abi + ". Keep NexusClient open while it downloads and extracts.";
    progressNode.hidden = false;
    progressBar.style.width = "0%";
    progressLabel.textContent = "Fetching runtime release metadata…";

    const id = "runtime-" + Date.now() + "-" + Math.random().toString(36).slice(2, 8);
    pending.set(id, {
      resolve: () => {
        activeDownload = false;
        progressNode.hidden = true;
        showReadyPrompt = !hadRuntimeBefore;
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
    try { window.NexusBridge.downloadRuntime(version, id); }
    catch (error) {
      const request = pending.get(id);
      pending.delete(id);
      if (request) request.reject(error);
    }
  }

  if (downloadButton) downloadButton.addEventListener("click", downloadRuntime);
  if (settingsButton) settingsButton.addEventListener("click", downloadRuntime);
  if (versionSelect) versionSelect.addEventListener("change", refreshStatus);
  if (continueButton) continueButton.addEventListener("click", () => {
    if (runtimeReady) { showReadyPrompt = false; overlay.hidden = true; }
  });

  refreshStatus();
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && !activeDownload) refreshStatus();
  });
})();
