//! Builds a deterministic Vanilla launch command from Mojang metadata.
//! This is a launch-planning layer only; it does not start a JVM or provide
//! the Android LWJGL/window/input backend.

use serde_json::Value;

#[derive(Debug, Clone)]
pub struct LaunchPaths<'a> {
    pub game_dir: &'a str,
    pub assets_dir: &'a str,
    pub asset_index: &'a str,
    pub natives_dir: &'a str,
    pub classpath: &'a str,
    pub library_dir: &'a str,
    pub host_os: &'a str,
    pub host_arch: &'a str,
}

#[derive(Debug, Clone)]
pub struct Player<'a> {
    pub name: &'a str,
    pub uuid: &'a str,
    pub access_token: &'a str,
}

pub fn build_vanilla_launch_spec(
    metadata_json: &str,
    plan_json: &str,
    paths: &LaunchPaths<'_>,
    player: &Player<'_>,
) -> Result<Value, String> {
    let metadata: Value = serde_json::from_str(metadata_json)
        .map_err(|error| format!("Invalid Mojang metadata: {error}"))?;
    let plan: Value = serde_json::from_str(plan_json)
        .map_err(|error| format!("Invalid Nexus install plan: {error}"))?;
    if plan.get("ok").and_then(Value::as_bool) != Some(true) {
        return Err("The Vanilla install plan is not marked as ready.".to_owned());
    }
    let version = string_field(&plan, "versionId")?;
    let metadata_version = string_field(&metadata, "id")?;
    if metadata_version != version {
        return Err("Mojang metadata and Nexus install plan refer to different versions.".to_owned());
    }
    if !valid_version_id(&version) {
        return Err("Minecraft version identifier is invalid.".to_owned());
    }
    let main_class = string_field(&plan, "mainClass")?;
    if !valid_main_class(&main_class) {
        return Err("Minecraft main class is invalid.".to_owned());
    }
    validate_absolute_path(paths.game_dir, "game directory")?;
    validate_absolute_path(paths.assets_dir, "assets directory")?;
    validate_absolute_path(paths.natives_dir, "native library directory")?;
    validate_absolute_path(paths.library_dir, "library directory")?;
    if paths.classpath.is_empty() || paths.classpath.len() > 512 * 1024
        || paths.classpath.split(':').any(|entry| validate_absolute_path(entry, "classpath entry").is_err()) {
        return Err("Minecraft classpath contains an invalid path.".to_owned());
    }
    if !valid_asset_index_id(paths.asset_index) {
        return Err("Minecraft asset index identifier is invalid.".to_owned());
    }
    if player.access_token.is_empty() || player.access_token.len() > 4096
        || player.access_token.chars().any(char::is_whitespace)
    {
        return Err("Player access token is missing or invalid.".to_owned());
    }
    if player.name.is_empty() || player.name.len() > 16
        || !player.name.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_') {
        return Err("Offline player name must be 1-16 ASCII letters, digits or underscores.".to_owned());
    }
    if player.uuid.len() != 32 || !player.uuid.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("Player UUID must contain exactly 32 hexadecimal characters.".to_owned());
    }

    let values = [
        ("auth_player_name", player.name),
        ("profile_name", player.name),
        ("version_name", version.as_str()),
        ("game_directory", paths.game_dir),
        ("assets_root", paths.assets_dir),
        ("game_assets", paths.assets_dir),
        ("assets_index_name", paths.asset_index),
        ("auth_uuid", player.uuid),
        ("auth_access_token", player.access_token),
        ("auth_session", player.access_token),
        ("auth_xuid", "0"),
        ("clientid", "00000000-0000-0000-0000-000000000000"),
        ("user_properties", "{}"),
        ("resolution_width", "854"),
        ("resolution_height", "480"),
        ("user_type", "legacy"),
        ("version_type", metadata.get("type").and_then(Value::as_str).unwrap_or("release")),
        ("natives_directory", paths.natives_dir),
        ("library_directory", paths.library_dir),
        ("classpath", paths.classpath),
        ("classpath_separator", ":"),
        ("launcher_name", "NexusClient"),
        ("launcher_version", "0.1.0"),
    ];
    let replace = |input: &str| -> Result<String, String> {
        let mut output = input.to_owned();
        for (key, value) in values {
            output = output.replace(&format!("${{{key}}}"), value);
        }
        if let Some(placeholder) = output.split("${").nth(1) {
            let name = placeholder.split('}').next().unwrap_or("unknown");
            return Err(format!("Unsupported Minecraft launch placeholder: ${{{name}}}"));
        }
        Ok(output)
    };

    let mut jvm_args = Vec::new();
    if let Some(arguments) = metadata.get("arguments").and_then(Value::as_object) {
        if let Some(items) = arguments.get("jvm").and_then(Value::as_array) {
            for item in items {
                if let Some(value) = argument_value(item, paths.host_os, paths.host_arch)? {
                    for argument in value {
                        jvm_args.push(replace(&argument)?);
                    }
                }
            }
        }
    }
    jvm_args.push(format!("-Djava.library.path={}", paths.natives_dir));
    jvm_args.push("-cp".to_owned());
    jvm_args.push(paths.classpath.to_owned());

    let mut game_args = Vec::new();
    if let Some(arguments) = metadata.get("arguments").and_then(Value::as_object) {
        if let Some(items) = arguments.get("game").and_then(Value::as_array) {
            for item in items {
                if let Some(value) = argument_value(item, paths.host_os, paths.host_arch)? {
                    for argument in value {
                        game_args.push(replace(&argument)?);
                    }
                }
            }
        }
    } else if let Some(legacy) = plan.get("legacyGameArguments").and_then(Value::as_array) {
        for value in legacy {
            if let Some(argument) = value.as_str() {
                game_args.push(replace(argument)?);
            }
        }
    } else {
        return Err("Version metadata contains no supported game arguments.".to_owned());
    }

    if game_args.is_empty() {
        return Err("Minecraft game arguments resolved to an empty list.".to_owned());
    }
    Ok(serde_json::json!({
        "ok": true,
        "versionId": version,
        "mainClass": main_class,
        "jvmArgs": jvm_args,
        "gameArgs": game_args,
        "classpath": paths.classpath,
        "gameDirectory": paths.game_dir,
        "nativesDirectory": paths.natives_dir,
        "requiresAndroidGraphicsBackend": true,
        "launchState": "planned_not_started"
    }))
}

fn valid_version_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value != "."
        && value != ".."
        && !value.contains("..")
        && value.bytes().all(|byte| {
            byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-' | b'+')
        })
}

fn valid_asset_index_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value != "."
        && value != ".."
        && value.bytes().all(|byte| {
            byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-')
        })
}

fn valid_main_class(value: &str) -> bool {
    if value.is_empty() || value.len() > 512 {
        return false;
    }
    value.split('.').all(|segment| {
        let mut bytes = segment.bytes();
        matches!(bytes.next(), Some(first) if first.is_ascii_alphabetic() || first == b'_' || first == b'    value.get(key).and_then(Value::as_str).map(str::to_owned)
        .ok_or_else(|| format!("Launch plan is missing '{key}'."))
}

fn argument_value(item: &Value, os: &str, arch: &str) -> Result<Option<Vec<String>>, String> {
    if let Some(value) = item.as_str() {
        return Ok(Some(vec![value.to_owned()]));
    }
    let object = item.as_object().ok_or("Minecraft argument entry is invalid.")?;
    let allowed = if let Some(rules) = object.get("rules") {
        let rules = rules.as_array().ok_or("Minecraft argument rules must be an array.")?;
        let mut result = false;
        for rule in rules {
            let rule = rule.as_object().ok_or("Minecraft argument rule is invalid.")?;
            let action = rule.get("action").and_then(Value::as_str)
                .ok_or("Minecraft argument rule has no action.")?;
            let mut matches = true;
            if let Some(condition) = rule.get("os").and_then(Value::as_object) {
                if let Some(name) = condition.get("name").and_then(Value::as_str) {
                    matches &= name == os;
                }
                if let Some(pattern) = condition.get("arch").and_then(Value::as_str) {
                    matches &= pattern == arch || (pattern == "x86" && arch == "x86");
                }
                if condition.contains_key("version") {
                    return Err("OS-version-dependent Minecraft arguments are not supported yet.".to_owned());
                }
            }
            if let Some(features) = rule.get("features").and_then(Value::as_object) {
                for (feature, expected) in features {
                    if !matches!(feature.as_str(),
                        "is_demo_user" | "has_custom_resolution" | "has_quick_plays_support"
                        | "is_quick_play_singleplayer" | "is_quick_play_multiplayer"
                        | "is_quick_play_realms") {
                        return Err("Unknown Minecraft launch feature is not supported.".to_owned());
                    }
                    let expected = expected.as_bool().ok_or("Minecraft feature rule is invalid.")?;
                    // NexusClient currently launches without demo, custom-resolution
                    // or quick-play flags. Their values are therefore false.
                    matches &= !expected;
                }
            }
            if matches {
                result = match action {
                    "allow" => true,
                    "disallow" => false,
                    _ => return Err("Unknown Minecraft argument rule action.".to_owned()),
                };
            }
        }
        result
    } else {
        true
    };
    if !allowed {
        return Ok(None);
    }
    let value = object.get("value").ok_or("Conditional Minecraft argument has no value.")?;
    if let Some(single) = value.as_str() {
        return Ok(Some(vec![single.to_owned()]));
    }
    let list = value.as_array().ok_or("Minecraft argument value must be a string or array.")?;
    let mut result = Vec::with_capacity(list.len());
    for item in list {
        result.push(item.as_str().ok_or("Minecraft argument array contains a non-string.")?.to_owned());
    }
    Ok(Some(result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_modern_vanilla_arguments_and_placeholders() {
        let metadata = serde_json::json!({
            "id":"1.21.4","type":"release",
            "arguments":{
                "jvm":["-Djava.io.tmpdir=${game_directory}/tmp"],
                "game":["--username","${auth_player_name}","--version","${version_name}"]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/data/user/0/site.nexusclient/files/nexusclient",
            assets_dir:"/data/user/0/site.nexusclient/files/nexusclient/assets",
            asset_index:"17",
            natives_dir:"/data/user/0/site.nexusclient/files/nexusclient/natives/1.21.4",
            classpath:"/libs/a.jar:/versions/1.21.4/1.21.4.jar",
            library_dir:"/libs",
            host_os:"linux",
            host_arch:"x86_64"
        };
        let player = Player { name:"NexusPlayer", uuid:"0123456789abcdef0123456789abcdef", access_token:"0" };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        assert_eq!(result["launchState"], "planned_not_started");
        assert!(result["jvmArgs"][0].as_str().unwrap().contains("/tmp"));
        assert_eq!(result["gameArgs"][1], "NexusPlayer");
        assert_eq!(result["gameArgs"][3], "1.21.4");
    }

    #[test]
    fn resolves_offline_auth_and_display_placeholders() {
        let metadata = serde_json::json!({
            "type":"release",
            "arguments":{
                "game":[
                    "--username","${auth_player_name}",
                    "--uuid","${auth_uuid}",
                    "--clientId","${clientid}",
                    "--xuid","${auth_xuid}",
                    "--userProperties","${user_properties}",
                    "--width","${resolution_width}",
                    "--height","${resolution_height}",
                    "--assets","${game_assets}"
                ]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/g/assets", asset_index:"19",
            natives_dir:"/g/natives", classpath:"/g/client.jar:/g/library.jar",
            library_dir:"/g/libraries", host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        let arguments = result["gameArgs"].as_array().unwrap();
        assert_eq!(arguments[1], "NexusPlayer");
        assert_eq!(arguments[3], "0123456789abcdef0123456789abcdef");
        assert_eq!(arguments[5], "00000000-0000-0000-0000-000000000000");
        assert_eq!(arguments[7], "0");
        assert_eq!(arguments[9], "{}");
        assert_eq!(arguments[11], "854");
        assert_eq!(arguments[13], "480");
        assert_eq!(arguments[15], "/g/assets");
    }

    #[test]
    fn rejects_unknown_launch_placeholders_instead_of_passing_them_to_minecraft() {
        let metadata = serde_json::json!({
            "id":"1.21.4","arguments":{"game":["--unsupported","${unknown_placeholder}"]}
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let error = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap_err();
        assert!(error.contains("unknown_placeholder"));
    }

    #[test]
    fn rejects_invalid_player_and_unready_plan() {
        let metadata = r#"{"arguments":{"game":["--demo"]}}"#;
        let plan = r#"{"ok":false}"#;
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"x86_64"
        };
        let player = Player { name:"bad name", uuid:"bad", access_token:"0" };
        assert!(build_vanilla_launch_spec(metadata, plan, &paths, &player).is_err());
    }
}
)
            && bytes.all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'    value.get(key).and_then(Value::as_str).map(str::to_owned)
        .ok_or_else(|| format!("Launch plan is missing '{key}'."))
}

fn argument_value(item: &Value, os: &str, arch: &str) -> Result<Option<Vec<String>>, String> {
    if let Some(value) = item.as_str() {
        return Ok(Some(vec![value.to_owned()]));
    }
    let object = item.as_object().ok_or("Minecraft argument entry is invalid.")?;
    let allowed = if let Some(rules) = object.get("rules") {
        let rules = rules.as_array().ok_or("Minecraft argument rules must be an array.")?;
        let mut result = false;
        for rule in rules {
            let rule = rule.as_object().ok_or("Minecraft argument rule is invalid.")?;
            let action = rule.get("action").and_then(Value::as_str)
                .ok_or("Minecraft argument rule has no action.")?;
            let mut matches = true;
            if let Some(condition) = rule.get("os").and_then(Value::as_object) {
                if let Some(name) = condition.get("name").and_then(Value::as_str) {
                    matches &= name == os;
                }
                if let Some(pattern) = condition.get("arch").and_then(Value::as_str) {
                    matches &= pattern == arch || (pattern == "x86" && arch == "x86");
                }
                if condition.contains_key("version") {
                    return Err("OS-version-dependent Minecraft arguments are not supported yet.".to_owned());
                }
            }
            if let Some(features) = rule.get("features").and_then(Value::as_object) {
                for (feature, expected) in features {
                    if !matches!(feature.as_str(),
                        "is_demo_user" | "has_custom_resolution" | "has_quick_plays_support"
                        | "is_quick_play_singleplayer" | "is_quick_play_multiplayer"
                        | "is_quick_play_realms") {
                        return Err("Unknown Minecraft launch feature is not supported.".to_owned());
                    }
                    let expected = expected.as_bool().ok_or("Minecraft feature rule is invalid.")?;
                    // NexusClient currently launches without demo, custom-resolution
                    // or quick-play flags. Their values are therefore false.
                    matches &= !expected;
                }
            }
            if matches {
                result = match action {
                    "allow" => true,
                    "disallow" => false,
                    _ => return Err("Unknown Minecraft argument rule action.".to_owned()),
                };
            }
        }
        result
    } else {
        true
    };
    if !allowed {
        return Ok(None);
    }
    let value = object.get("value").ok_or("Conditional Minecraft argument has no value.")?;
    if let Some(single) = value.as_str() {
        return Ok(Some(vec![single.to_owned()]));
    }
    let list = value.as_array().ok_or("Minecraft argument value must be a string or array.")?;
    let mut result = Vec::with_capacity(list.len());
    for item in list {
        result.push(item.as_str().ok_or("Minecraft argument array contains a non-string.")?.to_owned());
    }
    Ok(Some(result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_modern_vanilla_arguments_and_placeholders() {
        let metadata = serde_json::json!({
            "type":"release",
            "arguments":{
                "jvm":["-Djava.io.tmpdir=${game_directory}/tmp"],
                "game":["--username","${auth_player_name}","--version","${version_name}"]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/data/user/0/site.nexusclient/files/nexusclient",
            assets_dir:"/data/user/0/site.nexusclient/files/nexusclient/assets",
            asset_index:"17",
            natives_dir:"/data/user/0/site.nexusclient/files/nexusclient/natives/1.21.4",
            classpath:"/libs/a.jar:/versions/1.21.4/1.21.4.jar",
            library_dir:"/libs",
            host_os:"linux",
            host_arch:"x86_64"
        };
        let player = Player { name:"NexusPlayer", uuid:"0123456789abcdef0123456789abcdef", access_token:"0" };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        assert_eq!(result["launchState"], "planned_not_started");
        assert!(result["jvmArgs"][0].as_str().unwrap().contains("/tmp"));
        assert_eq!(result["gameArgs"][1], "NexusPlayer");
        assert_eq!(result["gameArgs"][3], "1.21.4");
    }

    #[test]
    fn resolves_offline_auth_and_display_placeholders() {
        let metadata = serde_json::json!({
            "type":"release",
            "arguments":{
                "game":[
                    "--username","${auth_player_name}",
                    "--uuid","${auth_uuid}",
                    "--clientId","${clientid}",
                    "--xuid","${auth_xuid}",
                    "--userProperties","${user_properties}",
                    "--width","${resolution_width}",
                    "--height","${resolution_height}",
                    "--assets","${game_assets}"
                ]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/g/assets", asset_index:"19",
            natives_dir:"/g/natives", classpath:"/g/client.jar:/g/library.jar",
            library_dir:"/g/libraries", host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        let arguments = result["gameArgs"].as_array().unwrap();
        assert_eq!(arguments[1], "NexusPlayer");
        assert_eq!(arguments[3], "0123456789abcdef0123456789abcdef");
        assert_eq!(arguments[5], "00000000-0000-0000-0000-000000000000");
        assert_eq!(arguments[7], "0");
        assert_eq!(arguments[9], "{}");
        assert_eq!(arguments[11], "854");
        assert_eq!(arguments[13], "480");
        assert_eq!(arguments[15], "/g/assets");
    }

    #[test]
    fn rejects_unknown_launch_placeholders_instead_of_passing_them_to_minecraft() {
        let metadata = serde_json::json!({
            "arguments":{"game":["--unsupported","${unknown_placeholder}"]}
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let error = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap_err();
        assert!(error.contains("unknown_placeholder"));
    }

    #[test]
    fn rejects_invalid_player_and_unready_plan() {
        let metadata = r#"{"arguments":{"game":["--demo"]}}"#;
        let plan = r#"{"ok":false}"#;
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"x86_64"
        };
        let player = Player { name:"bad name", uuid:"bad", access_token:"0" };
        assert!(build_vanilla_launch_spec(metadata, plan, &paths, &player).is_err());
    }
}
)
    })
}

fn validate_absolute_path(value: &str, label: &str) -> Result<(), String> {
    if value.is_empty()
        || value.len() > 4096
        || !value.starts_with('/')
        || value.bytes().any(|byte| byte == 0 || byte.is_ascii_control())
        || value.split('/').any(|part| part == "." || part == "..")
    {
        return Err(format!("The {label} is not a normalized absolute path."));
    }
    Ok(())
}

fn string_field(value: &Value, key: &str) -> Result<String, String> {
    value.get(key).and_then(Value::as_str).map(str::to_owned)
        .ok_or_else(|| format!("Launch plan is missing '{key}'."))
}

fn argument_value(item: &Value, os: &str, arch: &str) -> Result<Option<Vec<String>>, String> {
    if let Some(value) = item.as_str() {
        return Ok(Some(vec![value.to_owned()]));
    }
    let object = item.as_object().ok_or("Minecraft argument entry is invalid.")?;
    let allowed = if let Some(rules) = object.get("rules") {
        let rules = rules.as_array().ok_or("Minecraft argument rules must be an array.")?;
        let mut result = false;
        for rule in rules {
            let rule = rule.as_object().ok_or("Minecraft argument rule is invalid.")?;
            let action = rule.get("action").and_then(Value::as_str)
                .ok_or("Minecraft argument rule has no action.")?;
            let mut matches = true;
            if let Some(condition) = rule.get("os").and_then(Value::as_object) {
                if let Some(name) = condition.get("name").and_then(Value::as_str) {
                    matches &= name == os;
                }
                if let Some(pattern) = condition.get("arch").and_then(Value::as_str) {
                    matches &= pattern == arch || (pattern == "x86" && arch == "x86");
                }
                if condition.contains_key("version") {
                    return Err("OS-version-dependent Minecraft arguments are not supported yet.".to_owned());
                }
            }
            if let Some(features) = rule.get("features").and_then(Value::as_object) {
                for (feature, expected) in features {
                    if !matches!(feature.as_str(),
                        "is_demo_user" | "has_custom_resolution" | "has_quick_plays_support"
                        | "is_quick_play_singleplayer" | "is_quick_play_multiplayer"
                        | "is_quick_play_realms") {
                        return Err("Unknown Minecraft launch feature is not supported.".to_owned());
                    }
                    let expected = expected.as_bool().ok_or("Minecraft feature rule is invalid.")?;
                    // NexusClient currently launches without demo, custom-resolution
                    // or quick-play flags. Their values are therefore false.
                    matches &= !expected;
                }
            }
            if matches {
                result = match action {
                    "allow" => true,
                    "disallow" => false,
                    _ => return Err("Unknown Minecraft argument rule action.".to_owned()),
                };
            }
        }
        result
    } else {
        true
    };
    if !allowed {
        return Ok(None);
    }
    let value = object.get("value").ok_or("Conditional Minecraft argument has no value.")?;
    if let Some(single) = value.as_str() {
        return Ok(Some(vec![single.to_owned()]));
    }
    let list = value.as_array().ok_or("Minecraft argument value must be a string or array.")?;
    let mut result = Vec::with_capacity(list.len());
    for item in list {
        result.push(item.as_str().ok_or("Minecraft argument array contains a non-string.")?.to_owned());
    }
    Ok(Some(result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_modern_vanilla_arguments_and_placeholders() {
        let metadata = serde_json::json!({
            "type":"release",
            "arguments":{
                "jvm":["-Djava.io.tmpdir=${game_directory}/tmp"],
                "game":["--username","${auth_player_name}","--version","${version_name}"]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/data/user/0/site.nexusclient/files/nexusclient",
            assets_dir:"/data/user/0/site.nexusclient/files/nexusclient/assets",
            asset_index:"17",
            natives_dir:"/data/user/0/site.nexusclient/files/nexusclient/natives/1.21.4",
            classpath:"/libs/a.jar:/versions/1.21.4/1.21.4.jar",
            library_dir:"/libs",
            host_os:"linux",
            host_arch:"x86_64"
        };
        let player = Player { name:"NexusPlayer", uuid:"0123456789abcdef0123456789abcdef", access_token:"0" };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        assert_eq!(result["launchState"], "planned_not_started");
        assert!(result["jvmArgs"][0].as_str().unwrap().contains("/tmp"));
        assert_eq!(result["gameArgs"][1], "NexusPlayer");
        assert_eq!(result["gameArgs"][3], "1.21.4");
    }

    #[test]
    fn resolves_offline_auth_and_display_placeholders() {
        let metadata = serde_json::json!({
            "type":"release",
            "arguments":{
                "game":[
                    "--username","${auth_player_name}",
                    "--uuid","${auth_uuid}",
                    "--clientId","${clientid}",
                    "--xuid","${auth_xuid}",
                    "--userProperties","${user_properties}",
                    "--width","${resolution_width}",
                    "--height","${resolution_height}",
                    "--assets","${game_assets}"
                ]
            }
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/g/assets", asset_index:"19",
            natives_dir:"/g/natives", classpath:"/g/client.jar:/g/library.jar",
            library_dir:"/g/libraries", host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let result = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap();
        let arguments = result["gameArgs"].as_array().unwrap();
        assert_eq!(arguments[1], "NexusPlayer");
        assert_eq!(arguments[3], "0123456789abcdef0123456789abcdef");
        assert_eq!(arguments[5], "00000000-0000-0000-0000-000000000000");
        assert_eq!(arguments[7], "0");
        assert_eq!(arguments[9], "{}");
        assert_eq!(arguments[11], "854");
        assert_eq!(arguments[13], "480");
        assert_eq!(arguments[15], "/g/assets");
    }

    #[test]
    fn rejects_unknown_launch_placeholders_instead_of_passing_them_to_minecraft() {
        let metadata = serde_json::json!({
            "arguments":{"game":["--unsupported","${unknown_placeholder}"]}
        }).to_string();
        let plan = serde_json::json!({
            "ok":true,"versionId":"1.21.4","mainClass":"net.minecraft.client.main.Main"
        }).to_string();
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"aarch64"
        };
        let player = Player {
            name:"NexusPlayer",
            uuid:"0123456789abcdef0123456789abcdef",
            access_token:"0"
        };
        let error = build_vanilla_launch_spec(&metadata, &plan, &paths, &player).unwrap_err();
        assert!(error.contains("unknown_placeholder"));
    }

    #[test]
    fn rejects_invalid_player_and_unready_plan() {
        let metadata = r#"{"arguments":{"game":["--demo"]}}"#;
        let plan = r#"{"ok":false}"#;
        let paths = LaunchPaths {
            game_dir:"/g", assets_dir:"/a", asset_index:"1",
            natives_dir:"/n", classpath:"/c", library_dir:"/l",
            host_os:"linux", host_arch:"x86_64"
        };
        let player = Player { name:"bad name", uuid:"bad", access_token:"0" };
        assert!(build_vanilla_launch_spec(metadata, plan, &paths, &player).is_err());
    }
}
