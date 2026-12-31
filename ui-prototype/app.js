(() => {
  "use strict";

  const toastNode = document.getElementById("toast");
  const accountDialog = document.getElementById("account-dialog");
  const methodList = document.getElementById("method-list");
  const dialogTitle = document.getElementById("dialog-title");
  const profileDropdown = document.getElementById("profile-dropdown");
  const versionDropdown = document.getElementById("version-dropdown");
  let toastTimer = 0;
  let previousDialogView = "methods";

  function showToast(message) {
    toastNode.textContent = message;
    toastNode.classList.add("show");
    window.clearTimeout(toastTimer);
    toastTimer = window.setTimeout(() => toastNode.classList.remove("show"), 3200);
  }

  function closeDropdowns() {
    profileDropdown.hidden = true;
    versionDropdown.hidden = true;
    document.getElementById("profile-trigger").setAttribute("aria-expanded", "false");
    document.getElementById("version-trigger").setAttribute("aria-expanded", "false");
  }

  function setAccountName(name, provider) {
    document.getElementById("sidebar-account-name").textContent = name;
    document.getElementById("quick-account-name").textContent = name;
    document.getElementById("sidebar-account-type").textContent = provider + " Account";
    document.querySelectorAll("[data-profile]").forEach((item) => item.classList.remove("selected"));
    showToast("Preview profile selected: " + name + ". Real sign-in will be connected to the engine later.");
  }

  function showDialogView(view) {
    previousDialogView = view;
    methodList.hidden = view !== "methods";
    document.getElementById("offline-form").hidden = view !== "offline";
    document.getElementById("elyby-form").hidden = view !== "elyby";
    document.getElementById("microsoft-form").hidden = view !== "microsoft";
    dialogTitle.textContent = view === "methods" ? "Choose sign-in method" :
      view === "offline" ? "Offline account" :
      view === "elyby" ? "Sign in with Ely.by" : "Sign in with Microsoft";
  }

  function openAccounts() {
    closeDropdowns();
    showDialogView("methods");
    if (typeof accountDialog.showModal === "function") accountDialog.showModal();
    else showToast("Your browser does not support the account dialog.");
  }

  document.querySelectorAll("[data-open-accounts]").forEach((button) => button.addEventListener("click", openAccounts));

  document.getElementById("profile-trigger").addEventListener("click", () => {
    const next = profileDropdown.hidden;
    closeDropdowns();
    profileDropdown.hidden = !next;
    document.getElementById("profile-trigger").setAttribute("aria-expanded", String(next));
  });

  document.getElementById("version-trigger").addEventListener("click", () => {
    const next = versionDropdown.hidden;
    closeDropdowns();
    versionDropdown.hidden = !next;
    document.getElementById("version-trigger").setAttribute("aria-expanded", String(next));
  });

  document.addEventListener("click", (event) => {
    const inQuickSelect = event.target.closest(".quick-select");
    if (!inQuickSelect) closeDropdowns();
  });

  document.querySelectorAll("[data-add-account]").forEach((button) => button.addEventListener("click", openAccounts));

  document.querySelectorAll("[data-method]").forEach((button) => {
    button.addEventListener("click", () => {
      const provider = button.getAttribute("data-method");
      showDialogView(provider);
    });
  });

  document.querySelectorAll("[data-back-methods]").forEach((button) => button.addEventListener("click", () => showDialogView("methods")));

  document.getElementById("dialog-close").addEventListener("click", () => accountDialog.close());
  accountDialog.addEventListener("click", (event) => {
    if (event.target === accountDialog) accountDialog.close();
  });

  document.getElementById("offline-form").addEventListener("submit", (event) => {
    event.preventDefault();
    const name = document.getElementById("offline-name").value.trim();
    if (!/^[A-Za-z0-9_]{1,16}$/.test(name)) {
      showToast("Use 1–16 letters, numbers, or underscores for the offline name.");
      return;
    }
    setAccountName(name, "Offline");
    accountDialog.close();
  });

  document.getElementById("elyby-form").addEventListener("submit", (event) => {
    event.preventDefault();
    showToast("Ely.by sign-in is a visual placeholder here. No credentials were sent or stored.");
    document.getElementById("elyby-password").value = "";
  });

  document.getElementById("microsoft-continue").addEventListener("click", () => {
    showToast("Microsoft device-code sign-in will be connected when the Rust engine is integrated.");
  });

  document.querySelectorAll("[data-version]").forEach((button) => {
    button.addEventListener("click", () => {
      const version = button.getAttribute("data-version");
      document.getElementById("active-version").textContent = "Minecraft " + version;
      document.getElementById("hero-version").textContent = version;
      document.getElementById("version-description").textContent = version === "1.21.4" ? "The latest version" : "Selected version · not installed";
      document.querySelectorAll("[data-version]").forEach((item) => item.classList.toggle("selected", item === button));
      closeDropdowns();
      showToast("Selected version " + version + " in the UI preview.");
    });
  });

  document.querySelectorAll("[name='runtime']").forEach((radio) => {
    radio.addEventListener("change", () => {
      if (radio.checked) showToast("Runtime preference set to " + (radio.value === "rust" ? "Rust Native" : "JVM Java") + " in this preview.");
    });
  });

  document.querySelectorAll("[data-toast]").forEach((button) => {
    button.addEventListener("click", () => showToast(button.getAttribute("data-toast")));
  });

  document.getElementById("play-button").addEventListener("click", () => {
    const mode = document.querySelector("[name='runtime']:checked").value;
    showToast("Play is not connected yet. Selected runtime: " + (mode === "rust" ? "Rust Native" : "JVM") + ". This is UI phase 1.");
  });

  document.querySelectorAll("[data-page]").forEach((button) => {
    button.addEventListener("click", () => {
      document.querySelectorAll("[data-page]").forEach((item) => item.classList.toggle("active", item === button));
      const page = button.getAttribute("data-page");
      const labels = {
        profiler: "Profiler overview",
        statistics: "Statistics view will be added in the next UI pass.",
        achievements: "Achievements view will be added in the next UI pass.",
        history: "Play history will be connected to real session data later.",
        about: "NexusClient · Android Minecraft launcher"
      };
      if (page !== "profiler") showToast(labels[page]);
      else showToast("Profiler overview selected.");
    });
  });

  document.querySelectorAll("[data-profile]").forEach((button) => {
    button.addEventListener("click", () => {
      const name = button.getAttribute("data-profile");
      const provider = button.getAttribute("data-provider") || "Offline";
      setAccountName(name, provider);
      closeDropdowns();
    });
  });

  window.addEventListener("keydown", (event) => {
    if (event.key === "Escape") closeDropdowns();
  });
})();