use jni::objects::JClass;
use jni::sys::jstring;
use jni::JNIEnv;

/// JNI health check. This confirms the Android app is loading the native
/// Nexus Rust library, not a third-party launcher engine.
#[no_mangle]
pub extern "system" fn Java_site_nexusclient_NexusRustBackend_nativeBackendInfo(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let info = "Nexus Rust Backend 0.1.0 | Android JNI bridge active | game launch pipeline: not yet implemented";
    env.new_string(info)
        .expect("JNI string allocation failed")
        .into_raw()
}

/// Maps Minecraft's Java requirement to the launcher runtime family.
pub fn required_java(major: u32) -> u32 {
    match major {
        0..=16 => 8,
        17..=20 => 17,
        21..=24 => 21,
        _ => 25,
    }
}

#[cfg(test)]
mod tests {
    use super::required_java;

    #[test]
    fn java_runtime_mapping_is_stable() {
        assert_eq!(required_java(8), 8);
        assert_eq!(required_java(16), 8);
        assert_eq!(required_java(17), 17);
        assert_eq!(required_java(20), 17);
        assert_eq!(required_java(21), 21);
        assert_eq!(required_java(24), 21);
        assert_eq!(required_java(25), 25);
    }
}
