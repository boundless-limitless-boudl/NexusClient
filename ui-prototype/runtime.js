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
  const ALL_VERSIONS = ["8", "17", "21", "25"];
  let activeDownload = false;
  let queueRunning = false;
  let runtimeReady = false;
  let installedVersions = [];
  let queueMessage = "";

  const bridgeCallbacks = window.UnderskyeNative || {};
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
  window.UnderskyeNative = bridgeCallbacks;

  function parseStatus() {
    if (!window.UnderskyeBridge || typeof window.UnderskyeBridge.getRuntimeStatus !== "function") {
      return { ready: false, installed: [], abi: "unknown", api: 0, message: "Open Underskye Launcher from the Android APK to install Java." };
    }
    try { return JSON.parse(window.UnderskyeBridge.getRuntimeStatus()); }
    catch (_) { return { ready: false, installed: [], abi: "unknown", api: 0, message: "Could not read Android runtime status." }; }
  }

  function selectedVersion() { return versionSelect ? versionSelect.value : "21"; }

  function setProgress(received, total, version) {
    if (progressNode) progressNode.hidden = false;
    if (total > 0) {
      const percent = Math.max(0, Math.min(100, received / total * 100));
      progressBar.classList.remove("runtime-indeterminate");
      progressBar.style.width = percent.toFixed(1) + "%";
      progressLabel.textContent = "Java " + version + " · " + Math.floor(percent) + "% · " + formatBytes(received) + " / " + formatBytes(total);
    } else {
      progressBar.style.width = "100%";
      progressBar.classList.add("runtime-indeterminate");
      progressLabel.textContent = "Java " + version + " · " + formatBytes(received) + " downloaded";
    }
  }

  function formatBytes(value) {
    if (!Number.isFinite(value) || value < 0) return "—";
    return value >= 1024 * 1024 ? (value / (1024 * 1024)).toFixed(1) + " MB" : (value / 1024).toFixed(0) + " KB";
  }

  function updateStatusText(message) {
    if (settingsState) settingsState.textContent = message;
  }

  function refreshStatus() {
    const info = parseStatus();
    installedVersions = Array.isArray(info.installed) ? info.installed.map(String) : [];
    runtimeReady = installedVersions.length > 0;
    const version = selectedVersion();
    const selectedInstalled = installedVersions.includes(version);
    const supported = ["aarch64", "arm", "x86", "x86_64"].includes(info.abi);
    const installedLabel = installedVersions.length
      ? "Installed: Java " + installedVersions.join(", Java ") + " · " + info.abi
      : info.message + " · " + info.abi + " · Android API " + info.api;

    if (settingsState && !queueRunning) settingsState.textContent = installedLabel;
    if (continueButton) continueButton.disabled = !runtimeReady;
    if (downloadButton) {
      downloadButton.hidden = selectedInstalled || queueRunning;
      downloadButton.disabled = activeDownload || queueRunning || !supported;
      downloadButton.textContent = selectedInstalled ? "Java " + version + " already installed" : "Download Java " + version;
    }
    if (settingsButton) {
      settingsButton.textContent = selectedInstalled ? "Java " + version + " installed" : "Download Java " + version;
      settingsButton.disabled = activeDownload || queueRunning || !supported || selectedInstalled;
    }

    if (!window.UnderskyeBridge) {
      if (statusNode) statusNode.textContent = "Java Runtime Required";
      if (noteNode) noteNode.textContent = "Runtime installation works inside the Underskye Launcher Android APK, not a browser preview.";
      if (overlay) overlay.hidden = false;
    } else if (!supported) {
      if (statusNode) statusNode.textContent = "Unsupported Android architecture";
      if (noteNode) noteNode.textContent = "No compatible Java runtime package was found for " + info.abi + ".";
      if (overlay) overlay.hidden = !runtimeReady;
    } else if (queueRunning) {
      if (statusNode) statusNode.textContent = "Installing Java runtimes in the background…";
      if (noteNode) noteNode.textContent = "Underskye Launcher remains usable while the remaining Java versions download. Keep the app open for the downloads to finish.";
    } else if (runtimeReady) {
      if (statusNode) statusNode.textContent = "Java runtimes installed: " + installedVersions.join(", ");
      if (noteNode) noteNode.textContent = "Device architecture: " + info.abi + ". Missing versions can be retried from Settings → Java.";
      if (overlay) overlay.hidden = true;
    } else {
      if (statusNode) statusNode.textContent = "Java Runtime Required";
      if (noteNode) noteNode.textContent = "Underskye will download Java 8, 17, 21 and 25 for " + info.abi + ".";
      if (overlay) overlay.hidden = false;
    }
  }

  function downloadOne(version) {
    return new Promise((resolve, reject) => {
      const id = "runtime-" + Date.now() + "-" + version + "-" + Math.random().toString(36).slice(2, 8);
      pending.set(id, {
        resolve,
        reject,
        progress: (received, total) => setProgress(received, total, version)
      });
      try { window.UnderskyeBridge.downloadRuntime(version, id); }
      catch (error) {
        pending.delete(id);
        reject(error);
      }
    });
  }

  async function downloadAllMissing() {
    if (queueRunning) return;
    if (!window.UnderskyeBridge || typeof window.UnderskyeBridge.downloadRuntime !== "function") {
      refreshStatus();
      return;
    }
    const info = parseStatus();
    if (!["aarch64", "arm", "x86", "x86_64"].includes(info.abi)) {
      refreshStatus();
      return;
    }

    queueRunning = true;
    activeDownload = true;
    refreshStatus();
    const failures = [];
    const initial = parseStatus();
    const missing = ALL_VERSIONS.filter(version => !(initial.installed || []).map(String).includes(version));

    for (let index = 0; index < missing.length; index += 1) {
      const version = missing[index];
      if (statusNode) statusNode.textContent = "Downloading Java " + version + " (" + (index + 1) + "/" + missing.length + ")…";
      if (noteNode) noteNode.textContent = "Installing the Android-compatible Java " + version + " runtime. You can continue using Underskye Launcher while this runs.";
      updateStatusText("Downloading Java " + version + " (" + (index + 1) + "/" + missing.length + ") · " + info.abi);
      if (progressNode) progressNode.hidden = false;
      progressBar.style.width = "0%";
      progressBar.classList.add("runtime-indeterminate");
      progressLabel.textContent = "Preparing Java " + version + "…";
      try {
        await downloadOne(version);
      } catch (error) {
        failures.push("Java " + version + ": " + error.message);
      }
      const now = parseStatus();
      installedVersions = Array.isArray(now.installed) ? now.installed.map(String) : [];
      runtimeReady = installedVersions.length > 0;
      if (continueButton) continueButton.disabled = !runtimeReady;
      if (runtimeReady && overlay) overlay.hidden = true;
    }

    queueRunning = false;
    activeDownload = false;
    if (progressNode) progressNode.hidden = true;
    const finalInfo = parseStatus();
    installedVersions = Array.isArray(finalInfo.installed) ? finalInfo.installed.map(String) : [];
    runtimeReady = installedVersions.length > 0;
    if (failures.length) {
      queueMessage = "Installed Java " + installedVersions.join(", ") + ". Unavailable/failed: " + failures.join(" | ") + ".";
    } else {
      queueMessage = "All Java runtimes installed: " + installedVersions.join(", ") + ".";
    }
    updateStatusText(queueMessage);
    if (statusNode) statusNode.textContent = failures.length ? "Runtime setup completed with some unavailable versions" : "All Java runtimes are ready";
    if (noteNode) noteNode.textContent = queueMessage + " You can retry a failed version from Settings → Java when available.";
    if (overlay) overlay.hidden = runtimeReady;
    refreshStatus();
    updateStatusText(queueMessage);
  }

  function downloadSelectedManually() {
    if (queueRunning || activeDownload) return;
    const version = selectedVersion();
    const info = parseStatus();
    if (!ALL_VERSIONS.includes(version) || !["aarch64", "arm", "x86", "x86_64"].includes(info.abi)
        || installedVersions.includes(version)) {
      refreshStatus();
      return;
    }
    queueRunning = true;
    activeDownload = true;
    if (overlay) overlay.hidden = true;
    updateStatusText("Downloading Java " + version + " in the background…");
    downloadOne(version).then(() => {
      queueMessage = "Java " + version + " installed successfully.";
    }).catch(error => {
      queueMessage = "Java " + version + " installation failed: " + error.message;
    }).finally(() => {
      queueRunning = false;
      activeDownload = false;
      if (progressNode) progressNode.hidden = true;
      refreshStatus();
      updateStatusText(queueMessage);
    });
  }

  if (downloadButton) downloadButton.addEventListener("click", downloadSelectedManually);
  if (settingsButton) settingsButton.addEventListener("click", downloadSelectedManually);
  if (versionSelect) versionSelect.addEventListener("change", refreshStatus);
  if (continueButton) continueButton.addEventListener("click", () => {
    const info = parseStatus();
    if (Array.isArray(info.installed) && info.installed.length > 0 && overlay) {
      overlay.hidden = true;
    }
  });

  refreshStatus();
  downloadAllMissing();
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && !queueRunning) refreshStatus();
  });
})();