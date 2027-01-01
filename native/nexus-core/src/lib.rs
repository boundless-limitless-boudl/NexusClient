#![deny(warnings)]

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring};
use jni::JNIEnv;

pub mod launch;
pub mod metadata;
pub mod performance;

/// JNI health check. This reports the real implementation stage; it does not
/// claim that the Minecraft launch pipeline is already available.
#[no_mangle]
pub extern "system" fn Java_site_nexusclient_NexusRustBackend_nativeBackendInfo(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let info = "Underskye Rust Backend 0.2.0 | JNI active | adaptive JVM profile available | Minecraft Android graphics backend pending";
    match env.new_string(info) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Returns conservative JVM arguments using current system memory headroom.
/// The Java layer passes Android's total and available memory; the result is
/// a recommendation and is not applied until the real game-launch path uses it.
#[no_mangle]
pub extern "system" fn Java_site_nexusclient_NexusRustBackend_nativeBuildJvmArgs(
    env: JNIEnv,
    _class: JClass,
    total_ram_mb: jint,
    available_ram_mb: jint,
    low_ram_device: jboolean,
    java_major: jint,
) -> jstring {
    let result = if total_ram_mb <= 0 || available_ram_mb <= 0 || java_major <= 0 {
        Err("Invalid Android memory or Java version information.")
    } else {
        performance::build_jvm_args(
            java_major as u32,
            total_ram_mb as u32,
            available_ram_mb as u32,
            low_ram_device != 0,
        )
        .map(|args| args.join("\n"))
    };

    let response = match result {
        Ok(args) => args,
        Err(message) => format!("ERROR: {message}"),
    };
    match env.new_string(response) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Resolves a Mojang version JSON document into a verified vanilla
/// download/classpath plan. This does not start the JVM or game renderer.
#[no_mangle]
pub extern "system" fn Java_site_nexusclient_NexusRustBackend_nativeInspectVersionMetadata(
    mut env: JNIEnv,
    _class: JClass,
    metadata_json: JString,
    host_os: JString,
    host_arch: JString,
) -> jstring {
    let parse_input = (|| -> Result<String, String> {
        let metadata: String = env
            .get_string(&metadata_json)
            .map_err(|error| format!("Could not read metadata string: {error}"))?
            .into();
        let os: String = env
            .get_string(&host_os)
            .map_err(|error| format!("Could not read host OS: {error}"))?
            .into();
        let arch: String = env
            .get_string(&host_arch)
            .map_err(|error| format!("Could not read host architecture: {error}"))?
            .into();
        let host = metadata::HostPlatform { os, arch };
        match metadata::resolve_vanilla_metadata(&metadata, &host) {
            Ok(plan) => Ok(plan.to_string()),
            Err(message) => Ok(serde_json::json!({"ok": false, "error": message}).to_string()),
        }
    })();

    let response = match parse_input {
        Ok(value) => value,
        Err(message) => serde_json::json!({"ok": false, "error": message}).to_string(),
    };
    match env.new_string(response) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Resolves Mojang's modern or legacy game arguments into a launch specification.
/// This prepares arguments only; Android graphics and JVM execution remain separate.
#[no_mangle]
pub extern "system" fn Java_site_nexusclient_NexusRustBackend_nativeBuildVanillaLaunchSpec(
    mut env: JNIEnv,
    _class: JClass,
    metadata_json: JString,
    plan_json: JString,
    game_dir: JString,
    assets_dir: JString,
    asset_index: JString,
    natives_dir: JString,
    classpath: JString,
    library_dir: JString,
    host_os: JString,
    host_arch: JString,
    player_name: JString,
    player_uuid: JString,
    access_token: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let metadata: String = env.get_string(&metadata_json)
            .map_err(|error| format!("Could not read metadata: {error}"))?.into();
        let plan: String = env.get_string(&plan_json)
            .map_err(|error| format!("Could not read install plan: {error}"))?.into();
        let game_dir: String = env.get_string(&game_dir)
            .map_err(|error| format!("Could not read game directory: {error}"))?.into();
        let assets_dir: String = env.get_string(&assets_dir)
            .map_err(|error| format!("Could not read assets directory: {error}"))?.into();
        let asset_index: String = env.get_string(&asset_index)
            .map_err(|error| format!("Could not read asset index: {error}"))?.into();
        let natives_dir: String = env.get_string(&natives_dir)
            .map_err(|error| format!("Could not read natives directory: {error}"))?.into();
        let classpath: String = env.get_string(&classpath)
            .map_err(|error| format!("Could not read classpath: {error}"))?.into();
        let library_dir: String = env.get_string(&library_dir)
            .map_err(|error| format!("Could not read library directory: {error}"))?.into();
        let host_os: String = env.get_string(&host_os)
            .map_err(|error| format!("Could not read host OS: {error}"))?.into();
        let host_arch: String = env.get_string(&host_arch)
            .map_err(|error| format!("Could not read host architecture: {error}"))?.into();
        let player_name: String = env.get_string(&player_name)
            .map_err(|error| format!("Could not read player name: {error}"))?.into();
        let player_uuid: String = env.get_string(&player_uuid)
            .map_err(|error| format!("Could not read player UUID: {error}"))?.into();
        let access_token: String = env.get_string(&access_token)
            .map_err(|error| format!("Could not read access token: {error}"))?.into();
        let paths = launch::LaunchPaths {
            game_dir: &game_dir,
            assets_dir: &assets_dir,
            asset_index: &asset_index,
            natives_dir: &natives_dir,
            classpath: &classpath,
            library_dir: &library_dir,
            host_os: &host_os,
            host_arch: &host_arch,
        };
        let player = launch::Player {
            name: &player_name,
            uuid: &player_uuid,
            access_token: &access_token,
        };
        launch::build_vanilla_launch_spec(&metadata, &plan, &paths, &player)
            .map(|spec| spec.to_string())
    })();
    let response = match result {
        Ok(value) => value,
        Err(message) => serde_json::json!({"ok": false, "error": message}).to_string(),
    };
    match env.new_string(response) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Maps a Minecraft Java minimum requirement to the smallest supported
/// runtime family that satisfies it. Unsupported future requirements fail closed.
pub fn required_java(major: u32) -> Option<u32> {
    match major {
        1..=8 => Some(8),
        9..=17 => Some(17),
        18..=21 => Some(21),
        22..=25 => Some(25),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::required_java;
    use crate::performance::{build_jvm_args, recommend_heap_mb};

    #[test]
    fn java_runtime_mapping_rejects_unknown_majors() {
        assert_eq!(required_java(8), Some(8));
        assert_eq!(required_java(8), Some(8));
        assert_eq!(required_java(9), Some(17));
        assert_eq!(required_java(16), Some(17));
        assert_eq!(required_java(17), Some(17));
        assert_eq!(required_java(18), Some(21));
        assert_eq!(required_java(21), Some(21));
        assert_eq!(required_java(22), Some(25));
        assert_eq!(required_java(25), Some(25));
        assert_eq!(required_java(0), None);
        assert_eq!(required_java(26), None);
    }

    #[test]
    fn heap_budget_stays_inside_memory_headroom() {
        let heap = recommend_heap_mb(8192, 4096, false).unwrap();
        assert!(heap <= 4096 * 55 / 100);
        assert!(heap <= 8192 * 35 / 100);
        assert!(heap <= 3072);
        assert_eq!(heap % 128, 0);
    }

    #[test]
    fn low_ram_profile_has_a_smaller_cap() {
        let normal = recommend_heap_mb(4096, 2048, false).unwrap();
        let low_ram = recommend_heap_mb(4096, 2048, true).unwrap();
        assert!(low_ram <= 1024);
        assert!(low_ram <= normal);
    }

    #[test]
    fn insufficient_memory_is_not_hidden_by_a_fake_minimum() {
        assert_eq!(recommend_heap_mb(2048, 512, false), None);
        assert_eq!(recommend_heap_mb(0, 2048, false), None);
    }

    #[test]
    fn jvm_arguments_are_bounded_and_leave_gc_to_the_runtime() {
        for java_major in [8, 17, 21, 25] {
            let args = build_jvm_args(java_major, 8192, 4096, false).unwrap();
            assert!(args.iter().any(|arg| arg.starts_with("-Xmx")));
            assert!(args.iter().any(|arg| arg.starts_with("-Xms")));
            assert!(args.iter().any(|arg| arg == "-Djava.awt.headless=true"));
            assert!(!args.iter().any(|arg| arg.contains("UseG1GC")));
            assert!(!args.iter().any(|arg| arg.contains("MaxGCPauseMillis")));
            assert!(!args
                .iter()
                .any(|arg| arg.contains("ParallelRefProcEnabled")));
            assert!(!args.iter().any(|arg| arg.contains("AlwaysPreTouch")));
        }
        assert!(build_jvm_args(26, 8192, 4096, false).is_err());
    }
}
