const fs = require("node:fs");
const path = require("node:path");
const root = path.resolve(__dirname);
const html = fs.readFileSync(path.join(root, "index.html"), "utf8");
const appJs = fs.readFileSync(path.join(root, "app.js"), "utf8");
const installerJs = fs.readFileSync(path.join(root, "installer.js"), "utf8");
const runtimeJs = fs.readFileSync(path.join(root, "runtime.js"), "utf8");
const nativeBridgePath = path.resolve(root, "../app/src/main/java/site/nexusclient/NexusBridge.java");
if (!fs.existsSync(nativeBridgePath)) throw new Error("Android JavaScript bridge source is missing: " + nativeBridgePath);
const nativeBridge = fs.readFileSync(nativeBridgePath, "utf8");
const ids = [...html.matchAll(/\bid="([^"]+)"/g)].map((match) => match[1]);
const duplicates = ids.filter((id, index) => ids.indexOf(id) !== index);
if (duplicates.length) throw new Error("Duplicate HTML ids: " + [...new Set(duplicates)].join(", "));
for (const script of [...html.matchAll(/<script\s+src="\.\/([^"]+)"\s*><\/script>/g)]) {
  if (!fs.existsSync(path.join(root, script[1]))) throw new Error("Missing script file: " + script[1]);
}
for (const requiredId of [
  "downloads-page", "version-list", "version-search", "version-filter",
  "loader-grid", "download-client-button", "runtime-onboarding",
  "runtime-download-button", "runtime-onboarding-continue", "runtime-download-progress",
  "java-runtime-state", "runtime-settings-download"
]) {
  if (!ids.includes(requiredId)) throw new Error("Missing required HTML id: " + requiredId);
}
if (!appJs.includes("data-page")) throw new Error("Dashboard navigation binding is missing.");
if (!installerJs.includes("version_manifest_v2.json")) throw new Error("Official Mojang version manifest is not configured.");
if (!runtimeJs.includes("downloadRuntime")) throw new Error("Native Java runtime download binding is missing.");
if (!nativeBridge.includes("MessageDigest.getInstance(\"SHA-256\")") || !nativeBridge.includes("sha256Of(archive)")) throw new Error("Native runtime SHA-256 verification is missing.");
if (!html.includes("Download Java 21")) throw new Error("First-run runtime download action is missing.");
console.log("Underskye Launcher UI and Java runtime manager validation passed.");
