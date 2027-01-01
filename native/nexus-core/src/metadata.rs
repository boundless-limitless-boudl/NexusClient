//! Strict parsing and validation of Mojang's version metadata.
//!
//! This module only resolves metadata. It does not claim that the JVM,
//! renderer, natives, or game process can already be launched on Android.

use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::HashSet;

const MAX_LIBRARIES: usize = 2048;
const MAX_ARTIFACT_BYTES: u64 = 1024 * 1024 * 1024;
const MAX_TOTAL_LIBRARY_BYTES: u64 = 3 * 1024 * 1024 * 1024;
const MAX_ASSET_INDEX_BYTES: u64 = 64 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostPlatform {
    pub os: String,
    pub arch: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Artifact {
    path: String,
    url: String,
    sha1: String,
    size: u64,
}

pub fn resolve_vanilla_metadata(metadata_json: &str, host: &HostPlatform) -> Result<Value, String> {
    let root: Value = serde_json::from_str(metadata_json)
        .map_err(|error| format!("Invalid version metadata JSON: {error}"))?;
    let object = root
        .as_object()
        .ok_or_else(|| "Version metadata root must be a JSON object.".to_owned())?;

    let version_id = required_string(object, "id")?;
    validate_id(&version_id)?;
    let main_class = required_string(object, "mainClass")?;
    if main_class.trim().is_empty() || main_class.len() > 512 {
        return Err("Minecraft mainClass is empty or too long.".to_owned());
    }

    let java_major = resolve_java_requirement(&root, &version_id)?;
    let selected_java = select_supported_java(java_major)?;

    let downloads = root
        .get("downloads")
        .and_then(Value::as_object)
        .ok_or_else(|| "Version metadata is missing downloads.".to_owned())?;
    let client_value = downloads
        .get("client")
        .ok_or_else(|| "Version metadata is missing downloads.client.".to_owned())?;
    // Mojang's client download object has url/sha1/size but normally no path.
    // The launcher owns the conventional version-specific destination.
    let normalized_client = json!({
        "path": "client.jar",
        "url": client_value.get("url"),
        "sha1": client_value.get("sha1"),
        "size": client_value.get("size")
    });
    let client = parse_artifact(&normalized_client, "client", MAX_ARTIFACT_BYTES)?;

    let asset_index_value = root
        .get("assetIndex")
        .and_then(Value::as_object)
        .ok_or_else(|| "Version metadata is missing assetIndex.".to_owned())?;
    let asset_index_id = asset_index_value
        .get("id")
        .and_then(Value::as_str)
        .ok_or_else(|| "Asset index is missing its id.".to_owned())?;
    validate_id(asset_index_id)?;
    let asset_index = parse_artifact(
        &json!({
            "path": format!("indexes/{asset_index_id}.json"),
            "url": asset_index_value.get("url"),
            "sha1": asset_index_value.get("sha1"),
            "size": asset_index_value.get("size")
        }),
        "asset index",
        MAX_ASSET_INDEX_BYTES,
    )?;

    let library_values = root
        .get("libraries")
        .and_then(Value::as_array)
        .ok_or_else(|| "Version metadata is missing the libraries array.".to_owned())?;
    if library_values.len() > MAX_LIBRARIES {
        return Err("Version metadata contains too many libraries.".to_owned());
    }

    let mut libraries = Vec::new();
    let mut skipped_native_libraries = Vec::new();
    let mut seen_paths = HashSet::new();
    let mut total_library_bytes = 0_u64;

    for (index, library) in library_values.iter().enumerate() {
        let library_object = library
            .as_object()
            .ok_or_else(|| format!("Library entry {index} is not an object."))?;
        let name = library_object
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("unnamed-library")
            .to_owned();

        if !library_is_allowed(library, host)? {
            continue;
        }

        let downloads = library_object.get("downloads").and_then(Value::as_object);
        let artifact_value = downloads.and_then(|items| items.get("artifact"));
        if downloads
            .and_then(|items| items.get("classifiers"))
            .and_then(Value::as_object)
            .is_some()
        {
            // Preserve a diagnostic even when this Maven coordinate also has
            // a pure-Java artifact that is safe to download on Android.
            skipped_native_libraries.push(name.clone());
        }

        if let Some(value) = artifact_value {
            let artifact = parse_artifact(value, &format!("library {name}"), MAX_ARTIFACT_BYTES)?;
            let path = format!("libraries/{}", artifact.path);
            if !seen_paths.insert(path.clone()) {
                return Err(format!("Duplicate library artifact path: {path}"));
            }
            total_library_bytes = total_library_bytes
                .checked_add(artifact.size)
                .ok_or_else(|| "Total library size overflow.".to_owned())?;
            if total_library_bytes > MAX_TOTAL_LIBRARY_BYTES {
                return Err("Total selected library size exceeds the safety limit.".to_owned());
            }
            libraries.push(json!({
                "name": name,
                "path": path,
                "url": artifact.url,
                "sha1": artifact.sha1,
                "size": artifact.size
            }));
        } else if !skipped_native_libraries.iter().any(|entry| entry == &name) {
            return Err(format!(
                "Library '{name}' has no verified artifact and cannot be installed safely."
            ));
        }
    }

    let client_path = format!("versions/{version_id}/{version_id}.jar");
    let asset_index_path = asset_index.path.clone();
    let mut classpath = Vec::with_capacity(libraries.len() + 1);
    for library in &libraries {
        classpath.push(
            library
                .get("path")
                .and_then(Value::as_str)
                .ok_or_else(|| "Internal library path error.".to_owned())?
                .to_owned(),
        );
    }
    classpath.push(client_path.clone());

    let arguments = root.get("arguments").cloned().unwrap_or(Value::Null);
    let legacy_arguments = root
        .get("minecraftArguments")
        .and_then(Value::as_str)
        .map(parse_legacy_arguments)
        .transpose()?
        .unwrap_or_default();

    Ok(json!({
        "ok": true,
        "versionId": version_id,
        "mainClass": main_class,
        "javaRequirement": java_major,
        "javaRuntime": selected_java,
        "client": {
            "path": client_path,
            "url": client.url,
            "sha1": client.sha1,
            "size": client.size
        },
        "assetIndex": {
            "id": asset_index_id,
            "path": asset_index_path,
            "url": asset_index.url,
            "sha1": asset_index.sha1,
            "size": asset_index.size
        },
        "libraries": libraries,
        "libraryCount": libraries.len(),
        "totalLibraryBytes": total_library_bytes,
        "skippedDesktopNativeLibraries": skipped_native_libraries,
        "classpath": classpath,
        "arguments": arguments,
        "legacyGameArguments": legacy_arguments
    }))
}

fn required_string(object: &Map<String, Value>, key: &str) -> Result<String, String> {
    object
        .get(key)
        .and_then(Value::as_str)
        .map(str::to_owned)
        .ok_or_else(|| format!("Version metadata is missing string field '{key}'."))
}

fn validate_id(value: &str) -> Result<(), String> {
    if value.is_empty()
        || value == "."
        || value == ".."
        || value.len() > 128
        || !value.chars().all(|character| {
            character.is_ascii_alphanumeric() || matches!(character, '.' | '_' | '+' | '-')
        })
    {
        return Err("Version or asset index id contains unsafe characters.".to_owned());
    }
    Ok(())
}

fn resolve_java_requirement(root: &Value, version_id: &str) -> Result<u32, String> {
    let requested = root
        .get("javaVersion")
        .and_then(Value::as_object)
        .and_then(|java| java.get("majorVersion"))
        .and_then(Value::as_u64);

    let requested = match requested {
        Some(value) => u32::try_from(value)
            .map_err(|_| "Minecraft Java requirement is out of range.".to_owned())?,
        None => infer_legacy_java_requirement(version_id).ok_or_else(|| {
            "Version metadata has no Java requirement and its legacy version cannot be classified safely.".to_owned()
        })?,
    };
    Ok(requested)
}

/// Mojang metadata predating javaVersion.majorVersion needs a conservative
/// release-based fallback. 1.17 needs Java 16 (we supply 17); 1.20.5 moved to 21.
fn infer_legacy_java_requirement(version_id: &str) -> Option<u32> {
    let mut parts = version_id.split('.');
    if parts.next()? != "1" {
        return None;
    }
    let minor_text = parts.next()?;
    let minor_digits: String = minor_text
        .chars()
        .take_while(char::is_ascii_digit)
        .collect();
    let minor = minor_digits.parse::<u32>().ok()?;
    let patch_text = parts.next().unwrap_or("0");
    let patch_digits: String = patch_text
        .chars()
        .take_while(char::is_ascii_digit)
        .collect();
    let patch = if patch_digits.is_empty() {
        0
    } else {
        patch_digits.parse::<u32>().ok()?
    };

    match minor {
        0..=16 => Some(8),
        17 => Some(16),
        18..=19 => Some(17),
        20 if patch < 5 => Some(17),
        20..=21 => Some(21),
        _ => None,
    }
}

fn select_supported_java(major: u32) -> Result<u32, String> {
    match major {
        1..=8 => Ok(8),
        9..=17 => Ok(17),
        18..=21 => Ok(21),
        22..=25 => Ok(25),
        _ => Err(format!(
            "Minecraft requires Java {major}; supported runtime families are 8, 17, 21 and 25."
        )),
    }
}

fn parse_artifact(value: &Value, label: &str, max_size: u64) -> Result<Artifact, String> {
    let object = value
        .as_object()
        .ok_or_else(|| format!("{label} artifact is not an object."))?;
    let path = object
        .get("path")
        .and_then(Value::as_str)
        .ok_or_else(|| format!("{label} artifact is missing its path."))?;
    validate_relative_path(path)?;

    let url = object
        .get("url")
        .and_then(Value::as_str)
        .ok_or_else(|| format!("{label} artifact is missing its URL."))?;
    if !url.starts_with("https://") || url.len() > 2048 {
        return Err(format!("{label} artifact must use a valid HTTPS URL."));
    }

    let sha1 = object
        .get("sha1")
        .and_then(Value::as_str)
        .ok_or_else(|| format!("{label} artifact is missing its SHA-1 checksum."))?;
    if sha1.len() != 40 || !sha1.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err(format!("{label} artifact has an invalid SHA-1 checksum."));
    }

    let size = object
        .get("size")
        .and_then(Value::as_u64)
        .ok_or_else(|| format!("{label} artifact is missing a valid size."))?;
    if size == 0 || size > max_size {
        return Err(format!(
            "{label} artifact size is outside the accepted range."
        ));
    }

    Ok(Artifact {
        path: path.to_owned(),
        url: url.to_owned(),
        sha1: sha1.to_ascii_lowercase(),
        size,
    })
}

fn validate_relative_path(path: &str) -> Result<(), String> {
    if path.is_empty()
        || path.len() > 1024
        || path.starts_with('/')
        || path.contains('\\')
        || path.contains('\0')
    {
        return Err("Artifact path is empty, absolute, or contains invalid separators.".to_owned());
    }

    for segment in path.split('/') {
        if segment.is_empty()
            || segment == "."
            || segment == ".."
            || !segment.chars().all(|character| {
                character.is_ascii_alphanumeric() || matches!(character, '.' | '_' | '+' | '-')
            })
        {
            return Err(format!(
                "Artifact path contains an unsafe segment: {segment}"
            ));
        }
    }
    Ok(())
}

fn library_is_allowed(library: &Value, host: &HostPlatform) -> Result<bool, String> {
    let Some(rules) = library.get("rules") else {
        return Ok(true);
    };
    let rules = rules
        .as_array()
        .ok_or_else(|| "Library rules must be an array.".to_owned())?;
    if rules.len() > 256 {
        return Err("Library contains too many conditional rules.".to_owned());
    }

    // Mojang rules start denied when a rule list exists. The last matching
    // rule wins, as in the official launcher metadata format.
    let mut allowed = false;
    for rule in rules {
        let object = rule
            .as_object()
            .ok_or_else(|| "Library rule entry must be an object.".to_owned())?;
        for key in object.keys() {
            if !matches!(key.as_str(), "action" | "os" | "features") {
                return Err(format!("Unsupported library rule condition: {key}"));
            }
        }
        let action = object
            .get("action")
            .and_then(Value::as_str)
            .ok_or_else(|| "Library rule is missing its action.".to_owned())?;
        if action != "allow" && action != "disallow" {
            return Err(format!("Unsupported library rule action: {action}"));
        }
        if rule_conditions_match(object, host)? {
            allowed = action == "allow";
        }
    }
    Ok(allowed)
}

fn rule_conditions_match(rule: &Map<String, Value>, host: &HostPlatform) -> Result<bool, String> {
    if let Some(features) = rule.get("features") {
        let features = features
            .as_object()
            .ok_or_else(|| "Library rule features must be an object.".to_owned())?;
        // No launcher feature flags are supplied yet. Failing explicitly is
        // safer than silently omitting a dependency selected by such a rule.
        if !features.is_empty() {
            return Err(
                "Feature-dependent library rules are not supported by this installer yet."
                    .to_owned(),
            );
        }
    }

    if let Some(os) = rule.get("os") {
        let os = os
            .as_object()
            .ok_or_else(|| "Library rule os condition must be an object.".to_owned())?;
        for key in os.keys() {
            if !matches!(key.as_str(), "name" | "arch" | "version") {
                return Err(format!("Unsupported library OS condition: {key}"));
            }
        }
        if let Some(name_value) = os.get("name") {
            let name = name_value
                .as_str()
                .ok_or_else(|| "Library OS name condition must be a string.".to_owned())?;
            if name != host.os {
                return Ok(false);
            }
        }
        if let Some(arch_value) = os.get("arch") {
            let pattern = arch_value
                .as_str()
                .ok_or_else(|| "Library OS architecture condition must be a string.".to_owned())?;
            if pattern.len() > 256 {
                return Err("Library OS architecture rule is too long.".to_owned());
            }
            if !Regex::new(pattern)
                .map_err(|error| format!("Invalid OS architecture rule regex: {error}"))?
                .is_match(&host.arch)
            {
                return Ok(false);
            }
        }
        if os.contains_key("version") {
            return Err(
                "OS-version-dependent library rules require a tested Android OS mapping."
                    .to_owned(),
            );
        }
    }

    Ok(true)
}

/// Parses old minecraftArguments strings without invoking a shell.
/// Supports quoted words and backslash escaping, rejecting unclosed quotes.
fn parse_legacy_arguments(value: &str) -> Result<Vec<String>, String> {
    if value.len() > 64 * 1024 {
        return Err("Legacy Minecraft arguments exceed the size limit.".to_owned());
    }

    let mut arguments = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    let mut started = false;

    for character in value.chars() {
        if escaped {
            current.push(character);
            escaped = false;
            started = true;
            continue;
        }
        if character == '\\' {
            escaped = true;
            started = true;
            continue;
        }
        if let Some(active_quote) = quote {
            if character == active_quote {
                quote = None;
            } else {
                current.push(character);
            }
            started = true;
            continue;
        }
        match character {
            '"' | '\'' => {
                quote = Some(character);
                started = true;
            }
            character if character.is_whitespace() => {
                if started {
                    arguments.push(std::mem::take(&mut current));
                    started = false;
                }
            }
            _ => {
                current.push(character);
                started = true;
            }
        }
    }

    if escaped {
        current.push('\\');
    }
    if quote.is_some() {
        return Err("Legacy Minecraft arguments contain an unclosed quote.".to_owned());
    }
    if started {
        arguments.push(current);
    }
    Ok(arguments)
}

#[cfg(test)]
mod tests {
    use super::{
        parse_legacy_arguments, resolve_vanilla_metadata, select_supported_java, HostPlatform,
    };
    use serde_json::{json, Value};

    fn host() -> HostPlatform {
        HostPlatform {
            os: "linux".to_owned(),
            arch: "aarch64".to_owned(),
        }
    }

    fn valid_metadata() -> String {
        serde_json::json!({
            "id": "1.21.4",
            "mainClass": "net.minecraft.client.main.Main",
            "javaVersion": {"majorVersion": 21},
            "downloads": {
                "client": {
                    "url": "https://piston-data.mojang.com/client.jar",
                    "sha1": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "size": 1000000
                }
            },
            "assetIndex": {
                "id": "19",
                "url": "https://piston-meta.mojang.com/assets/index.json",
                "sha1": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "size": 2000
            },
            "libraries": [
                {
                    "name": "org.example:library:1.0",
                    "downloads": {
                        "artifact": {
                            "path": "org/example/library/1.0/library-1.0.jar",
                            "url": "https://libraries.minecraft.net/org/example/library/1.0/library-1.0.jar",
                            "sha1": "cccccccccccccccccccccccccccccccccccccccc",
                            "size": 4096
                        }
                    }
                }
            ],
            "arguments": {"game": ["--username", "Player"]}
        }).to_string()
    }

    #[test]
    fn resolves_verified_client_asset_index_and_library_paths() {
        let result = resolve_vanilla_metadata(&valid_metadata(), &host()).unwrap();
        assert_eq!(result["ok"], Value::Bool(true));
        assert_eq!(result["versionId"], "1.21.4");
        assert_eq!(result["javaRequirement"], 21);
        assert_eq!(result["javaRuntime"], 21);
        assert_eq!(result["client"]["path"], "versions/1.21.4/1.21.4.jar");
        assert_eq!(result["assetIndex"]["path"], "indexes/19.json");
        assert_eq!(result["libraryCount"], 1);
        assert_eq!(
            result["libraries"][0]["path"],
            "libraries/org/example/library/1.0/library-1.0.jar"
        );
        assert_eq!(result["classpath"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn rejects_invalid_json_and_missing_launch_metadata() {
        assert!(resolve_vanilla_metadata("{", &host()).is_err());
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata.as_object_mut().unwrap().remove("mainClass");
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());
    }

    #[test]
    fn rejects_unsafe_version_ids_and_paths() {
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["id"] = Value::String("../bad".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());

        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["id"] = Value::String("..".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());

        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["assetIndex"]["id"] = Value::String(".".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());

        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["libraries"][0]["downloads"]["artifact"]["path"] =
            Value::String("../../outside.jar".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());
    }

    #[test]
    fn rejects_invalid_checksums_and_non_https_urls() {
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["downloads"]["client"]["sha1"] = Value::String("not-a-hash".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());

        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["downloads"]["client"]["url"] =
            Value::String("http://piston-data.mojang.com/client.jar".to_owned());
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());
    }

    #[test]
    fn evaluates_ordered_os_rules_and_skips_desktop_native_classifiers() {
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["libraries"]
            .as_array_mut()
            .unwrap()
            .push(serde_json::json!({
                "name": "org.example:windows-only:1.0",
                "rules": [
                    {"action": "allow", "os": {"name": "windows"}}
                ],
                "downloads": {
                    "artifact": {
                        "path": "org/example/windows/1.0/windows.jar",
                        "url": "https://libraries.minecraft.net/windows.jar",
                        "sha1": "dddddddddddddddddddddddddddddddddddddddd",
                        "size": 100
                    }
                }
            }));
        metadata["libraries"]
            .as_array_mut()
            .unwrap()
            .push(serde_json::json!({
                "name": "org.example:desktop-native:1.0",
                "downloads": {
                    "classifiers": {
                        "natives-linux": {
                            "path": "org/example/native.jar",
                            "url": "https://libraries.minecraft.net/native.jar",
                            "sha1": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
                            "size": 100
                        }
                    }
                }
            }));
        let result = resolve_vanilla_metadata(&metadata.to_string(), &host()).unwrap();
        assert_eq!(result["libraryCount"], 1);
        assert_eq!(
            result["skippedDesktopNativeLibraries"][0],
            "org.example:desktop-native:1.0"
        );
    }

    #[test]
    fn infers_java_for_legacy_minecraft_metadata_without_java_version() {
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata.as_object_mut().unwrap().remove("javaVersion");

        metadata["id"] = Value::String("1.12.2".to_owned());
        assert_eq!(
            resolve_vanilla_metadata(&metadata.to_string(), &host()).unwrap()["javaRuntime"],
            8
        );

        metadata["id"] = Value::String("1.17.1".to_owned());
        assert_eq!(
            resolve_vanilla_metadata(&metadata.to_string(), &host()).unwrap()["javaRuntime"],
            17
        );

        metadata["id"] = Value::String("1.20.5".to_owned());
        assert_eq!(
            resolve_vanilla_metadata(&metadata.to_string(), &host()).unwrap()["javaRuntime"],
            21
        );
    }

    #[test]
    fn rejects_feature_and_os_version_rules_instead_of_silently_skipping_libraries() {
        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["libraries"][0]["rules"] = json!([
            {"action": "allow", "features": {"is_demo_user": false}}
        ]);
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());

        let mut metadata: Value = serde_json::from_str(&valid_metadata()).unwrap();
        metadata["libraries"][0]["rules"] = json!([
            {"action": "allow", "os": {"name": "linux", "version": "^14\\."}}
        ]);
        assert!(resolve_vanilla_metadata(&metadata.to_string(), &host()).is_err());
    }

    #[test]
    fn chooses_only_a_supported_runtime_not_below_requirement() {
        assert_eq!(select_supported_java(8).unwrap(), 8);
        assert_eq!(select_supported_java(9).unwrap(), 17);
        assert_eq!(select_supported_java(17).unwrap(), 17);
        assert_eq!(select_supported_java(18).unwrap(), 21);
        assert_eq!(select_supported_java(21).unwrap(), 21);
        assert_eq!(select_supported_java(22).unwrap(), 25);
        assert_eq!(select_supported_java(25).unwrap(), 25);
        assert!(select_supported_java(26).is_err());
    }

    #[test]
    fn parses_legacy_game_arguments_without_shell_execution() {
        let args = parse_legacy_arguments("--username \"Player One\" --accessToken abc").unwrap();
        assert_eq!(
            args,
            vec!["--username", "Player One", "--accessToken", "abc"]
        );
        assert!(parse_legacy_arguments("--username \"unterminated").is_err());
    }
}
