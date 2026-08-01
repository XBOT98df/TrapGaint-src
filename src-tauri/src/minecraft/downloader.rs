use futures_util::StreamExt;
use sha1::{Digest, Sha1};
use std::io::Write;
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::Semaphore;

/// Shared HTTP client for connection pooling - optimized for high-speed downloads
pub fn create_client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent("MinecraftLauncher/1.0")
        .timeout(std::time::Duration::from_secs(300)) // 5 min timeout for large files
        .connect_timeout(std::time::Duration::from_secs(15)) // Faster connect timeout
        .pool_max_idle_per_host(64) // More connections per host
        .pool_idle_timeout(std::time::Duration::from_secs(90))
        .tcp_nodelay(true) // Disable Nagle's algorithm for faster small packets
        .tcp_keepalive(std::time::Duration::from_secs(30))
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
}

/// Create a high-performance client for bulk downloads
pub fn create_bulk_client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent("MinecraftLauncher/1.0")
        .timeout(std::time::Duration::from_secs(60))
        .connect_timeout(std::time::Duration::from_secs(10))
        .pool_max_idle_per_host(128) // Maximum connections for bulk downloads
        .pool_idle_timeout(std::time::Duration::from_secs(60))
        .tcp_nodelay(true)
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
}

/// Download task for parallel processing
#[derive(Clone)]
pub struct DownloadTask {
    pub url: String,
    pub path: PathBuf,
    pub fallback_urls: Vec<String>,
    pub expected_sha1: Option<String>,
}

/// Download a single file with retries - optimized for speed
pub async fn download_file_with_client(
    client: &reqwest::Client,
    url: &str,
    path: &PathBuf,
    expected_sha1: Option<&str>,
) -> Result<(), String> {
    // Create parent directory if needed
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).ok();
    }

    let response = client
        .get(url)
        .send()
        .await
        .map_err(|e| format!("Download failed: {}", e))?;

    if !response.status().is_success() {
        return Err(format!(
            "Download failed with status: {}",
            response.status()
        ));
    }

    // Get content length for pre-allocation
    let _content_length = response.content_length();

    let tmp_path = path.with_extension(format!(
        "tmp.{}",
        uuid::Uuid::new_v4()
            .to_string()
            .replace("-", "")
            .chars()
            .take(8)
            .collect::<String>()
    ));

    // Use buffered writer for better I/O performance
    let file = match std::fs::File::create(&tmp_path) {
        Ok(f) => f,
        Err(e) => return Err(e.to_string()),
    };
    let mut writer = std::io::BufWriter::with_capacity(256 * 1024, file); // 256KB buffer

    let mut stream = response.bytes_stream();

    let mut hasher = Sha1::new();

    while let Some(chunk) = stream.next().await {
        match chunk {
            Ok(chunk) => {
                hasher.update(&chunk);
                if let Err(e) = writer.write_all(&chunk) {
                    let _ = std::fs::remove_file(&tmp_path);
                    return Err(e.to_string());
                }
            }
            Err(e) => {
                let _ = std::fs::remove_file(&tmp_path);
                return Err(e.to_string());
            }
        }
    }

    if let Err(e) = writer.flush() {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(e.to_string());
    }

    // Verify SHA-1 if provided
    if let Some(expected) = expected_sha1 {
        let actual = format!("{:x}", hasher.finalize());
        if !actual.eq_ignore_ascii_case(expected) {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(format!(
                "Hash mismatch! Expected {}, got {}",
                expected, actual
            ));
        }
    }

    // Ensure writer is dropped before renaming (especially important on Windows)
    drop(writer);

    if let Err(e) = std::fs::rename(&tmp_path, path) {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(e.to_string());
    }

    Ok(())
}

/// Download a file with retries and fallback URLs - faster retry logic
pub async fn download_with_retries(
    client: &reqwest::Client,
    task: &DownloadTask,
    max_retries: u32,
) -> Result<(), String> {
    // Skip only if the existing file passes validation (hash when available,
    // structural zip check otherwise) — a truncated file must be re-downloaded.
    if task.path.exists() {
        if existing_file_ok(&task.path, task.expected_sha1.as_deref()) {
            return Ok(());
        }
        let _ = std::fs::remove_file(&task.path);
    }

    // Try primary URL first with minimal delay between retries
    for attempt in 0..max_retries {
        match download_file_with_client(
            client,
            &task.url,
            &task.path,
            task.expected_sha1.as_deref(),
        )
        .await
        {
            Ok(_) => return Ok(()),
            Err(e) => {
                if attempt < max_retries - 1 {
                    // Shorter delay: 50ms, 100ms, 150ms
                    tokio::time::sleep(tokio::time::Duration::from_millis(
                        50 * (attempt as u64 + 1),
                    ))
                    .await;
                } else {
                    // Try fallback URLs immediately without delay
                    for fallback_url in &task.fallback_urls {
                        match download_file_with_client(
                            client,
                            fallback_url,
                            &task.path,
                            task.expected_sha1.as_deref(),
                        )
                        .await
                        {
                            Ok(_) => return Ok(()),
                            Err(fallback_err) => {
                                // Log fallback failure but continue trying other fallbacks
                                println!(
                                    "[WARN] Fallback URL failed: {} - {}",
                                    fallback_url, fallback_err
                                );
                            }
                        }
                    }
                    // If all fallbacks failed, return the original error
                    return Err(format!(
                        "All download attempts failed for {}: {}",
                        task.url, e
                    ));
                }
            }
        }
    }

    Err("Max retries exceeded".to_string())
}

/// Progress callback type
pub type ProgressCallback<'a> = &'a (dyn Fn(f32, String) + Send + Sync);

/// Download multiple files in parallel with a concurrency limit - HIGH SPEED VERSION
pub async fn download_parallel<F>(
    tasks: Vec<DownloadTask>,
    max_concurrent: usize,
    progress_callback: F,
    base_progress: f32,
    progress_range: f32,
    progress_label: &str,
) -> (usize, usize)
where
    F: Fn(f32, String) + Send + Sync,
{
    if tasks.is_empty() {
        return (0, 0);
    }

    // Use bulk client for better connection pooling
    let client = Arc::new(create_bulk_client());
    let semaphore = Arc::new(Semaphore::new(max_concurrent));
    let _total = tasks.len();
    let completed = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let failed = Arc::new(std::sync::atomic::AtomicUsize::new(0));

    // Filter out files that are already present AND valid; corrupt leftovers are
    // removed here so the download starts clean.
    let tasks_to_download: Vec<_> = tasks
        .into_iter()
        .filter(|t| {
            if !t.path.exists() {
                return true;
            }
            if existing_file_ok(&t.path, t.expected_sha1.as_deref()) {
                return false;
            }
            let _ = std::fs::remove_file(&t.path);
            true
        })
        .collect();
    let actual_total = tasks_to_download.len();

    if actual_total == 0 {
        progress_callback(
            base_progress + progress_range,
            format!("{} (all cached)", progress_label),
        );
        return (0, 0);
    }

    let mut handles = Vec::with_capacity(actual_total);

    for task in tasks_to_download {
        let client = Arc::clone(&client);
        let semaphore = Arc::clone(&semaphore);
        let completed = Arc::clone(&completed);
        let failed = Arc::clone(&failed);

        let handle = tokio::spawn(async move {
            // Add timeout per task to prevent individual downloads from hanging
            let download_future = async {
                let _permit = semaphore.acquire().await.unwrap();

                // Use 3 retries for better reliability
                download_with_retries(&client, &task, 3).await
            };

            // 60 second timeout per file
            let result =
                match tokio::time::timeout(std::time::Duration::from_secs(60), download_future)
                    .await
                {
                    Ok(r) => r,
                    Err(_) => {
                        println!("[WARN] Download timeout for: {}", task.url);
                        Err("Download timeout".to_string())
                    }
                };

            if result.is_err() {
                failed.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            }

            completed.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            result
        });

        handles.push(handle);
    }

    // Update progress more frequently for better UX
    let mut last_reported = 0;
    loop {
        let current = completed.load(std::sync::atomic::Ordering::Relaxed);
        if current != last_reported {
            let progress =
                base_progress + (progress_range * (current as f32 / actual_total as f32));
            progress_callback(
                progress,
                format!("{} ({}/{})...", progress_label, current, actual_total),
            );
            last_reported = current;
        }

        if current >= actual_total {
            break;
        }

        // Faster progress updates (50ms instead of 100ms)
        tokio::time::sleep(tokio::time::Duration::from_millis(50)).await;
    }

    // Wait for all downloads to complete
    for handle in handles {
        let _ = handle.await;
    }

    let downloaded = actual_total - failed.load(std::sync::atomic::Ordering::Relaxed);
    let failed_count = failed.load(std::sync::atomic::Ordering::Relaxed);

    progress_callback(
        base_progress + progress_range,
        format!(
            "{} complete ({} downloaded, {} failed)",
            progress_label, downloaded, failed_count
        ),
    );

    (downloaded, failed_count)
}

/// Verify a file's SHA1 hash matches the expected hex string.
/// Returns true if the file exists, is non-empty, and its hash matches.
/// Returns false if the file is missing, empty, or has a different hash.
pub fn file_hash_matches(path: &PathBuf, expected_sha1_hex: &str) -> bool {
    match std::fs::File::open(path) {
        Ok(mut file) => {
            // Fast path: zero-byte files are always invalid (interrupted download stub).
            if let Ok(metadata) = file.metadata() {
                if metadata.len() == 0 {
                    return false;
                }
            }
            let mut hasher = Sha1::new();
            if std::io::copy(&mut file, &mut hasher).is_err() {
                return false;
            }
            let actual = format!("{:x}", hasher.finalize());
            actual.eq_ignore_ascii_case(expected_sha1_hex)
        }
        Err(_) => false,
    }
}

/// Decide whether an already-present file can be trusted instead of re-downloading.
/// With a SHA1 this is a full hash check. Without one (Fabric/Quilt/old-Forge Maven
/// libraries carry no hashes), fall back to structural checks: non-empty, and for
/// .jar/.zip files the ZIP magic ("PK") — a truncated download from an interrupted
/// first run (very common on Windows: AV interference, process kill mid-install)
/// fails these and gets re-fetched instead of being reused forever.
pub fn existing_file_ok(path: &PathBuf, expected_sha1: Option<&str>) -> bool {
    if let Some(sha1) = expected_sha1 {
        return file_hash_matches(path, sha1);
    }
    let meta = match std::fs::metadata(path) {
        Ok(m) => m,
        Err(_) => return false,
    };
    if meta.len() == 0 {
        return false;
    }
    let is_zip_like = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.eq_ignore_ascii_case("jar") || e.eq_ignore_ascii_case("zip"))
        .unwrap_or(false);
    if is_zip_like {
        use std::io::Read;
        let mut magic = [0u8; 2];
        match std::fs::File::open(path).and_then(|mut f| f.read_exact(&mut magic).map(|_| ())) {
            Ok(()) => {
                if &magic != b"PK" {
                    return false;
                }
            }
            Err(_) => return false,
        }
        // A jar's central directory lives at the END of the file, so a truncated
        // download still starts with "PK". Cheap tail check: the End Of Central
        // Directory record signature (PK\x05\x06) must appear in the last 64KiB.
        if !zip_has_eocd(path, meta.len()) {
            return false;
        }
    }
    true
}

/// Look for the ZIP End-Of-Central-Directory signature in the file tail.
fn zip_has_eocd(path: &PathBuf, len: u64) -> bool {
    use std::io::{Read, Seek, SeekFrom};
    const EOCD: [u8; 4] = [0x50, 0x4B, 0x05, 0x06];
    let mut f = match std::fs::File::open(path) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let tail_len = len.min(64 * 1024 + 22);
    if f.seek(SeekFrom::End(-(tail_len as i64))).is_err() {
        return false;
    }
    let mut buf = Vec::with_capacity(tail_len as usize);
    if f.read_to_end(&mut buf).is_err() {
        return false;
    }
    buf.windows(4).any(|w| w == EOCD)
}

/// Download assets in parallel (optimized for many small files)
pub async fn download_assets_parallel<F>(
    objects: &serde_json::Map<String, serde_json::Value>,
    objects_dir: &PathBuf,
    progress_callback: F,
    base_progress: f32,
    progress_range: f32,
    label: &str,
) -> (usize, usize)
where
    F: Fn(f32, String) + Send + Sync,
{
    let mut tasks = Vec::new();

    // Full SHA1 of every existing asset on every launch costs seconds (hundreds of
    // MB hashed serially, re-scanned by antivirus on Windows). Downloads are already
    // SHA1-verified at write time by download_with_retries, so the per-launch check
    // only needs to catch interrupted-download stubs — an exact size match from the
    // asset index does that (stubs/truncations never land on the exact byte count).
    // LAPETUS_STRICT_ASSET_VERIFY=1 restores full hashing (also used by repair).
    let strict_asset_verify = std::env::var("LAPETUS_STRICT_ASSET_VERIFY")
        .map(|value| value == "1" || value.eq_ignore_ascii_case("true"))
        .unwrap_or(false);

    for (_name, obj) in objects.iter() {
        if let Some(hash) = obj["hash"].as_str() {
            let prefix = &hash[..2];
            let asset_dir = objects_dir.join(prefix);
            let asset_path = asset_dir.join(hash);

            let existing_ok = if !asset_path.exists() {
                false
            } else if strict_asset_verify {
                file_hash_matches(&asset_path, hash)
            } else if let Some(expected_size) = obj["size"].as_u64() {
                std::fs::metadata(&asset_path)
                    .map(|m| m.len() == expected_size && expected_size > 0)
                    .unwrap_or(false)
            } else {
                // No size in the index: fall back to the full hash check.
                file_hash_matches(&asset_path, hash)
            };
            if existing_ok {
                continue;
            }

            // Stale/empty/corrupt file: remove it so the downloader starts clean.
            if asset_path.exists() {
                let _ = std::fs::remove_file(&asset_path);
            }

            let url = format!(
                "https://resources.download.minecraft.net/{}/{}",
                prefix, hash
            );
            tasks.push(DownloadTask {
                url,
                path: asset_path,
                fallback_urls: vec![],
                expected_sha1: Some(hash.to_string()),
            });
        }
    }

    // Use HIGH concurrency for small asset files (32 concurrent downloads)
    download_parallel(
        tasks,
        32,
        progress_callback,
        base_progress,
        progress_range,
        label,
    )
    .await
}

/// The OS name Mojang's library `rules` use for this platform.
pub fn manifest_os_name() -> &'static str {
    #[cfg(target_os = "windows")]
    {
        "windows"
    }
    #[cfg(target_os = "macos")]
    {
        "osx"
    }
    #[cfg(target_os = "linux")]
    {
        "linux"
    }
}

/// Mojang's per-OS library filter: an entry that carries `rules` is used only when
/// they resolve to `allow` for this platform. Entries without `rules` always apply.
pub fn library_allowed_on_this_os(lib: &serde_json::Value) -> bool {
    let current_os = manifest_os_name();
    let rules = match lib.get("rules").and_then(|r| r.as_array()) {
        Some(rules) => rules,
        None => return true,
    };

    let mut allowed = false;
    for rule in rules {
        let action = rule["action"].as_str().unwrap_or("allow");
        if let Some(os) = rule.get("os") {
            if let Some(name) = os["name"].as_str() {
                if name == current_os && action == "allow" {
                    allowed = true;
                } else if name == current_os && action == "disallow" {
                    return false;
                }
            }
        } else if action == "allow" {
            allowed = true;
        }
    }
    allowed
}

/// True for a legacy natives-only entry: `downloads.classifiers` with no
/// `downloads.artifact` (LWJGL 2 / JInput / Twitch on 1.8 through 1.16).
///
/// Such a library has no plain jar at all. The natives step downloads the
/// classifier that matches this machine and unpacks the shared objects, and the
/// jar itself is never a classpath entry, so the library downloader has nothing
/// to fetch for it. Sending it to the Maven-coordinate branch instead asks every
/// repository for `<artifact>-<version>.jar`, which does not exist — the 404 was
/// counted as a failed library and aborted the whole install (vanilla 1.12.2,
/// 1.8.9 and 1.8 could never finish installing).
pub fn is_natives_only_library(lib: &serde_json::Value) -> bool {
    match lib.get("downloads") {
        Some(downloads) => {
            downloads.get("artifact").is_none() && downloads.get("classifiers").is_some()
        }
        None => false,
    }
}

/// True when an `artifact` block carries no usable URL. Loader installers list the
/// jars they build on this machine with `"url": ""` (Forge does this for its patched
/// client jar), so there is nothing to fetch and a blank URL must never be treated
/// as a failed download.
pub fn artifact_is_locally_provided(artifact: &serde_json::Value) -> bool {
    artifact
        .get("url")
        .and_then(|u| u.as_str())
        .map(|url| url.trim().is_empty())
        .unwrap_or(true)
}

/// Work out which library files still have to be fetched. Split out of
/// `download_libraries_parallel` so the manifest shape handling can be tested
/// without touching the network.
pub fn plan_library_tasks(
    libraries: &[&serde_json::Value],
    libraries_dir: &PathBuf,
) -> Vec<DownloadTask> {
    let mut tasks = Vec::new();

    for lib in libraries {
        if !library_allowed_on_this_os(lib) {
            continue;
        }

        // Natives are the natives step's job; there is no jar to download here.
        if is_natives_only_library(lib) {
            continue;
        }

        // New format: downloads.artifact
        if let Some(artifact) = lib.get("downloads").and_then(|d| d.get("artifact")) {
            if artifact_is_locally_provided(artifact) {
                continue;
            }
            if let (Some(url), Some(path)) = (artifact["url"].as_str(), artifact["path"].as_str()) {
                // Convert forward slashes to platform-specific path separators
                let normalized_path = path.replace('/', std::path::MAIN_SEPARATOR_STR);
                let lib_path = libraries_dir.join(&normalized_path);
                let expected_sha1 = artifact
                    .get("sha1")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                // Re-download when the on-disk jar fails hash/structure validation —
                // a bare exists() check would reuse a truncated jar forever.
                if !lib_path.exists() || !existing_file_ok(&lib_path, expected_sha1.as_deref()) {
                    if lib_path.exists() {
                        let _ = std::fs::remove_file(&lib_path);
                    }
                    tasks.push(DownloadTask {
                        url: url.to_string(),
                        path: lib_path,
                        fallback_urls: vec![],
                        expected_sha1,
                    });
                }
            }
        }
        // Old format: Maven coordinates (Fabric/Quilt/old Forge ship no `downloads`)
        else if let Some(name) = lib.get("name").and_then(|n| n.as_str()) {
            let parts: Vec<&str> = name.split(':').collect();
            if parts.len() >= 3 {
                let group = parts[0].replace('.', "/");
                let artifact = parts[1];
                let version = parts[2];
                let classifier = parts.get(3).map(|s| *s);

                let jar_name = if let Some(cls) = classifier {
                    format!("{}-{}-{}.jar", artifact, version, cls)
                } else {
                    format!("{}-{}.jar", artifact, version)
                };

                let lib_path = libraries_dir
                    .join(&group)
                    .join(artifact)
                    .join(version)
                    .join(&jar_name);

                if !lib_path.exists() || !existing_file_ok(&lib_path, None) {
                    if lib_path.exists() {
                        let _ = std::fs::remove_file(&lib_path);
                    }
                    let base_url = lib.get("url").and_then(|u| u.as_str()).unwrap_or("");
                    let primary_url = format!(
                        "{}{}/{}/{}/{}",
                        base_url, group, artifact, version, jar_name
                    );

                    let fallback_urls = vec![
                        format!(
                            "https://maven.fabricmc.net/{}/{}/{}/{}",
                            group, artifact, version, jar_name
                        ),
                        format!(
                            "https://libraries.minecraft.net/{}/{}/{}/{}",
                            group, artifact, version, jar_name
                        ),
                        format!(
                            "https://maven.minecraftforge.net/{}/{}/{}/{}",
                            group, artifact, version, jar_name
                        ),
                    ];

                    tasks.push(DownloadTask {
                        url: if primary_url.starts_with("http") {
                            primary_url
                        } else {
                            fallback_urls[0].clone()
                        },
                        path: lib_path,
                        fallback_urls,
                        expected_sha1: None,
                    });
                }
            }
        }
    }

    tasks
}

/// Download libraries in parallel
pub async fn download_libraries_parallel<F>(
    libraries: &[&serde_json::Value],
    libraries_dir: &PathBuf,
    progress_callback: F,
    base_progress: f32,
    progress_range: f32,
) -> (usize, usize)
where
    F: Fn(f32, String) + Send + Sync,
{
    let tasks = plan_library_tasks(libraries, libraries_dir);

    // Use higher concurrency for libraries (16 concurrent downloads)
    download_parallel(
        tasks,
        16,
        progress_callback,
        base_progress,
        progress_range,
        "Downloading libraries",
    )
    .await
}

#[cfg(test)]
mod library_plan_tests {
    use super::*;

    /// A directory that does not exist, so every eligible library counts as missing
    /// and the planner's shape handling is what the assertions observe.
    fn empty_libraries_dir() -> PathBuf {
        PathBuf::from("/nonexistent-trapgaint-libraries-for-tests")
    }

    fn plan(libs: &[serde_json::Value]) -> Vec<DownloadTask> {
        let refs: Vec<&serde_json::Value> = libs.iter().collect();
        plan_library_tasks(&refs, &empty_libraries_dir())
    }

    /// Verbatim from vanilla 1.12.2: classifiers and a `natives` map, no `artifact`.
    fn legacy_natives_only() -> Vec<serde_json::Value> {
        vec![
            serde_json::json!({
                "name": "org.lwjgl.lwjgl:lwjgl-platform:2.9.2-nightly-20140822",
                "natives": {"linux": "natives-linux", "osx": "natives-osx", "windows": "natives-windows"},
                "rules": [{"action": "allow", "os": {"name": "osx"}}],
                "downloads": {"classifiers": {
                    "natives-linux": {"path": "org/lwjgl/lwjgl/lwjgl-platform/2.9.2-nightly-20140822/lwjgl-platform-2.9.2-nightly-20140822-natives-linux.jar", "sha1": "aa", "url": "https://libraries.minecraft.net/x-linux.jar"},
                    "natives-osx": {"path": "org/lwjgl/lwjgl/lwjgl-platform/2.9.2-nightly-20140822/lwjgl-platform-2.9.2-nightly-20140822-natives-osx.jar", "sha1": "bb", "url": "https://libraries.minecraft.net/x-osx.jar"},
                    "natives-windows": {"path": "org/lwjgl/lwjgl/lwjgl-platform/2.9.2-nightly-20140822/lwjgl-platform-2.9.2-nightly-20140822-natives-windows.jar", "sha1": "cc", "url": "https://libraries.minecraft.net/x-windows.jar"}
                }}
            }),
            serde_json::json!({
                "name": "net.java.jinput:jinput-platform:2.0.5",
                "natives": {"linux": "natives-linux", "osx": "natives-osx", "windows": "natives-windows"},
                "downloads": {"classifiers": {
                    "natives-osx": {"path": "net/java/jinput/jinput-platform/2.0.5/jinput-platform-2.0.5-natives-osx.jar", "sha1": "dd", "url": "https://libraries.minecraft.net/j-osx.jar"}
                }}
            }),
            // 1.8/1.8.9 ship this one with no classifier for macOS at all.
            serde_json::json!({
                "name": "tv.twitch:twitch-external-platform:4.5",
                "natives": {"windows": "natives-windows-${arch}"},
                "downloads": {"classifiers": {
                    "natives-windows-32": {"path": "tv/twitch/twitch-external-platform/4.5/twitch-external-platform-4.5-natives-windows-32.jar", "sha1": "ee", "url": "https://libraries.minecraft.net/t-32.jar"},
                    "natives-windows-64": {"path": "tv/twitch/twitch-external-platform/4.5/twitch-external-platform-4.5-natives-windows-64.jar", "sha1": "ff", "url": "https://libraries.minecraft.net/t-64.jar"}
                }}
            }),
        ]
    }

    #[test]
    fn legacy_natives_only_libraries_are_never_guessed_as_plain_jars() {
        for lib in legacy_natives_only() {
            assert!(
                is_natives_only_library(&lib),
                "{} should be recognised as natives-only",
                lib["name"]
            );
        }
        // No task at all: these have no plain jar, and asking for one 404s and used
        // to abort the install of every version from 1.8 to 1.16.
        assert!(
            plan(&legacy_natives_only()).is_empty(),
            "natives-only libraries must not produce download tasks"
        );
    }

    #[test]
    fn modern_artifact_library_is_planned_from_its_own_url() {
        let libs = vec![serde_json::json!({
            "name": "com.mojang:patchy:1.3.9",
            "downloads": {"artifact": {
                "path": "com/mojang/patchy/1.3.9/patchy-1.3.9.jar",
                "sha1": "aaaabbbbccccddddeeeeffff0000111122223333",
                "url": "https://libraries.minecraft.net/com/mojang/patchy/1.3.9/patchy-1.3.9.jar"
            }}
        })];
        let tasks = plan(&libs);
        assert_eq!(tasks.len(), 1);
        assert_eq!(
            tasks[0].url,
            "https://libraries.minecraft.net/com/mojang/patchy/1.3.9/patchy-1.3.9.jar"
        );
        assert_eq!(
            tasks[0].expected_sha1.as_deref(),
            Some("aaaabbbbccccddddeeeeffff0000111122223333")
        );
        assert!(tasks[0]
            .path
            .ends_with("com/mojang/patchy/1.3.9/patchy-1.3.9.jar"));
    }

    #[test]
    fn library_with_both_artifact_and_classifiers_still_fetches_its_artifact() {
        // 1.12.2's lwjgl-platform:2.9.4-nightly-20150209 shape: the natives step takes
        // the classifiers, the artifact is a normal classpath jar.
        let libs = vec![serde_json::json!({
            "name": "ca.weblite:java-objc-bridge:1.0.0",
            "natives": {"osx": "natives-osx"},
            "downloads": {
                "artifact": {
                    "path": "ca/weblite/java-objc-bridge/1.0.0/java-objc-bridge-1.0.0.jar",
                    "url": "https://libraries.minecraft.net/ca/weblite/java-objc-bridge/1.0.0/java-objc-bridge-1.0.0.jar"
                },
                "classifiers": {
                    "natives-osx": {"path": "ca/weblite/java-objc-bridge/1.0.0/java-objc-bridge-1.0.0-natives-osx.jar", "url": "https://libraries.minecraft.net/n.jar"}
                }
            }
        })];
        assert!(!is_natives_only_library(&libs[0]));
        let tasks = plan(&libs);
        assert_eq!(tasks.len(), 1);
        assert!(tasks[0].url.ends_with("java-objc-bridge-1.0.0.jar"));
    }

    #[test]
    fn maven_only_library_keeps_its_repository_fallbacks() {
        // Fabric/Quilt/old Forge: a name and a repository, no `downloads` block.
        let libs = vec![serde_json::json!({
            "name": "net.fabricmc:tiny-mappings-parser:0.3.0+build.17",
            "url": "https://maven.fabricmc.net/"
        })];
        let tasks = plan(&libs);
        assert_eq!(tasks.len(), 1);
        assert_eq!(
            tasks[0].url,
            "https://maven.fabricmc.net/net/fabricmc/tiny-mappings-parser/0.3.0+build.17/tiny-mappings-parser-0.3.0+build.17.jar"
        );
        assert_eq!(tasks[0].fallback_urls.len(), 3);
    }

    #[test]
    fn library_ruled_out_for_this_os_is_skipped() {
        let libs = vec![serde_json::json!({
            "name": "example:only-elsewhere:1.0",
            "rules": [{"action": "allow", "os": {"name": "some-other-os"}}],
            "downloads": {"artifact": {"path": "example/only-elsewhere/1.0/only-elsewhere-1.0.jar", "url": "https://example.invalid/only-elsewhere-1.0.jar"}}
        })];
        assert!(!library_allowed_on_this_os(&libs[0]));
        assert!(plan(&libs).is_empty());
    }

    #[test]
    fn library_without_rules_applies_everywhere() {
        let lib = serde_json::json!({"name": "com.mojang:patchy:1.3.9"});
        assert!(library_allowed_on_this_os(&lib));
    }

    #[test]
    fn locally_built_forge_jar_is_not_a_download() {
        // Forge's own version JSON: the patched client jar it produces during install
        // is listed with a blank URL. Nothing can be fetched for it.
        let libs = vec![serde_json::json!({
            "name": "net.minecraftforge:forge:1.21.11-61.1.0:client",
            "downloads": {"artifact": {
                "path": "net/minecraftforge/forge/1.21.11-61.1.0/forge-1.21.11-61.1.0-client.jar",
                "url": ""
            }}
        })];
        assert!(artifact_is_locally_provided(
            &libs[0]["downloads"]["artifact"]
        ));
        assert!(plan(&libs).is_empty());
    }

    #[test]
    fn artifact_with_a_real_url_is_not_treated_as_local() {
        let artifact = serde_json::json!({
            "path": "com/mojang/patchy/1.3.9/patchy-1.3.9.jar",
            "url": "https://libraries.minecraft.net/com/mojang/patchy/1.3.9/patchy-1.3.9.jar"
        });
        assert!(!artifact_is_locally_provided(&artifact));
    }
}
