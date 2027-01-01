/// Conservative JVM memory sizing and GC defaults for Android.
const MIN_HEAP_MB: u32 = 768;
const NORMAL_HEAP_CAP_MB: u32 = 3072;
const LOW_RAM_HEAP_CAP_MB: u32 = 1024;

/// Computes an aligned heap budget without treating all device RAM as free.
/// Returns None when the available headroom is too small for a stable session.
pub fn recommend_heap_mb(
    total_ram_mb: u32,
    available_ram_mb: u32,
    low_ram_device: bool,
) -> Option<u32> {
    if total_ram_mb == 0 || available_ram_mb == 0 {
        return None;
    }

    let available = available_ram_mb.min(total_ram_mb);
    let (reserve_mb, available_percent, total_percent, hard_cap) = if low_ram_device {
        (768, 40, 25, LOW_RAM_HEAP_CAP_MB)
    } else {
        (1280, 55, 35, NORMAL_HEAP_CAP_MB)
    };

    let raw_budget = total_ram_mb
        .saturating_sub(reserve_mb)
        .min(available.saturating_mul(available_percent) / 100)
        .min(total_ram_mb.saturating_mul(total_percent) / 100)
        .min(hard_cap);

    let aligned_budget = (raw_budget / 128) * 128;
    (aligned_budget >= MIN_HEAP_MB).then_some(aligned_budget)
}

/// Builds a small, deliberately conservative baseline. Avoids experimental
/// and vendor-specific flags that can make different Android JREs fail to boot.
pub fn build_jvm_args(
    java_major: u32,
    total_ram_mb: u32,
    available_ram_mb: u32,
    low_ram_device: bool,
) -> Result<Vec<String>, &'static str> {
    if !matches!(java_major, 8 | 17 | 21 | 25) {
        return Err("The requested Java runtime is not supported by this build.");
    }

    let heap_mb = recommend_heap_mb(total_ram_mb, available_ram_mb, low_ram_device)
        .ok_or("Not enough free memory headroom for the minimum safe Java heap.")?;
    let initial_heap_mb = if heap_mb >= 1024 { 256 } else { 128 };

    Ok(vec![
        format!("-Xms{initial_heap_mb}M"),
        format!("-Xmx{heap_mb}M"),
        "-XX:+UseG1GC".to_owned(),
        "-XX:MaxGCPauseMillis=100".to_owned(),
        "-XX:+ParallelRefProcEnabled".to_owned(),
        "-Djava.awt.headless=true".to_owned(),
        "-Dfile.encoding=UTF-8".to_owned(),
    ])
}
