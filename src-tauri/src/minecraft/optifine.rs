//! Standalone OptiFine support, used automatically by the TrapGaint Client loader.
//!
//! OptiFine ships one jar that is both its installer and its mod. Installing it
//! "standalone" (no Forge, no Fabric) means putting that jar plus a launchwrapper
//! on the classpath and booting `net.minecraft.launchwrapper.Launch` with
//! `--tweakClass optifine.OptiFineTweaker` instead of Minecraft's own main class.
//! That is all this module prepares; the launch wiring lives in mod.rs.
//!
//! The downloaded jar cannot go on the classpath as-is, though: inside it the
//! patched game classes are xdelta deltas under `patch/`, and the runtime
//! transformer resolves them by the *dotted* class name launchwrapper hands it
//! against *slash*-named zip entries. That only ever lines up for classes in the
//! default package — the obfuscated ones — so any class Mojang leaves under a
//! real package name is left vanilla while the obfuscated classes patched
//! against it are replaced. See `ensure_optifine_patched_jar`.

use super::downloader;
use serde::Deserialize;
use std::path::{Path, PathBuf};

/// BMCLAPI is the only OptiFine index with a stable JSON shape; optifine.net
/// only serves an HTML download page behind an adfly-style redirect.
const BMCLAPI_OPTIFINE: &str = "https://bmclapi2.bangbang93.com/optifine";
const LAUNCHWRAPPER_FALLBACK_URL: &str =
    "https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar";

pub const OPTIFINE_MAIN_CLASS: &str = "net.minecraft.launchwrapper.Launch";
pub const OPTIFINE_TWEAK_CLASS: &str = "optifine.OptiFineTweaker";

/// How long to stop re-asking after a version turns out to have no OptiFine
/// build. Without this every launch of e.g. a snapshot would stall on HTTP.
const UNAVAILABLE_TTL_SECS: u64 = 6 * 60 * 60;

#[derive(Debug, Clone, Deserialize)]
struct BmclOptiFineEntry {
    mcversion: String,
    #[serde(rename = "type")]
    kind: String,
    patch: String,
}

#[derive(Debug, Clone)]
pub struct OptiFineRelease {
    pub mc_version: String,
    pub kind: String,
    pub patch: String,
}

impl OptiFineRelease {
    /// "1.16.5_HD_U_G8" - the Maven-style version OptiFine's own installer uses.
    pub fn artifact_version(&self) -> String {
        format!("{}_{}_{}", self.mc_version, self.kind, self.patch)
    }

    fn download_url(&self) -> String {
        format!(
            "{}/{}/{}/{}",
            BMCLAPI_OPTIFINE, self.mc_version, self.kind, self.patch
        )
    }
}

#[derive(Debug, Clone)]
pub struct OptiFineArtifacts {
    pub optifine_jar: PathBuf,
    pub launchwrapper_jar: PathBuf,
    pub release: OptiFineRelease,
}

fn is_preview_patch(patch: &str) -> bool {
    let lowered = patch.to_ascii_lowercase();
    lowered.starts_with("pre") || lowered.starts_with("beta") || lowered.starts_with("alpha")
}

/// Rank a patch label like "G8" or "H_9" so the newest build sorts last.
/// Unparseable labels rank lowest rather than winning by accident.
fn patch_rank(patch: &str) -> (u32, u32) {
    let mut letter = 0u32;
    let mut number = 0u32;
    for character in patch.chars() {
        if character.is_ascii_alphabetic() {
            // Only the first letter is the release series (G, H, I...).
            if letter == 0 {
                letter = character.to_ascii_uppercase() as u32;
            }
        } else if character.is_ascii_digit() {
            number = number.saturating_mul(10) + character.to_digit(10).unwrap_or(0);
        }
    }
    (letter, number)
}

/// Newest stable build for the exact Minecraft version, ignoring previews unless
/// nothing else exists.
fn pick_release(entries: Vec<BmclOptiFineEntry>, mc_version: &str) -> Option<OptiFineRelease> {
    let mut best: Option<BmclOptiFineEntry> = None;
    for entry in entries {
        if entry.mcversion != mc_version || entry.patch.is_empty() || entry.kind.is_empty() {
            continue;
        }
        let better = match best.as_ref() {
            None => true,
            Some(current) => {
                let current_preview = is_preview_patch(&current.patch);
                let entry_preview = is_preview_patch(&entry.patch);
                if current_preview != entry_preview {
                    // A stable build always beats a preview.
                    current_preview
                } else {
                    patch_rank(&entry.patch) > patch_rank(&current.patch)
                }
            }
        };
        if better {
            best = Some(entry);
        }
    }

    best.map(|entry| OptiFineRelease {
        mc_version: entry.mcversion,
        kind: entry.kind,
        patch: entry.patch,
    })
}

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0)
}

/// True when `path` is a readable zip that contains `entry`.
fn jar_contains_entry(path: &Path, entry: &str) -> bool {
    let Ok(file) = std::fs::File::open(path) else {
        return false;
    };
    let Ok(mut archive) = zip::ZipArchive::new(file) else {
        return false;
    };
    let found = archive.by_name(entry).is_ok();
    found
}

/// True when `path` is a readable zip with at least one entry under `prefix`.
fn jar_has_entry_prefix(path: &Path, prefix: &str) -> bool {
    let Ok(file) = std::fs::File::open(path) else {
        return false;
    };
    let Ok(mut archive) = zip::ZipArchive::new(file) else {
        return false;
    };
    (0..archive.len()).any(|index| {
        archive
            .by_index_raw(index)
            .map(|entry| entry.name().starts_with(prefix))
            .unwrap_or(false)
    })
}

/// True when `jar` is a resolved OptiFine library rather than the installer:
/// the tweaker is present and no `patch/` delta is left to apply.
fn is_resolved_optifine_jar(jar: &Path) -> bool {
    jar_contains_entry(jar, "optifine/OptiFineTweaker.class") && !jar_has_entry_prefix(jar, "patch/")
}

/// First `launchwrapper-of-*.jar` bundled inside an OptiFine installer, if any.
/// Newer OptiFine builds ship their own fork; older ones expect Mojang's 1.12.
fn bundled_launchwrapper_name(installer: &Path) -> Option<String> {
    let file = std::fs::File::open(installer).ok()?;
    let mut archive = zip::ZipArchive::new(file).ok()?;
    for index in 0..archive.len() {
        let Ok(entry) = archive.by_index(index) else {
            continue;
        };
        let name = entry.name().to_string();
        let leaf = name.rsplit('/').next().unwrap_or(&name);
        if leaf.starts_with("launchwrapper-of-") && leaf.ends_with(".jar") {
            return Some(name);
        }
    }
    None
}

impl super::MinecraftLauncher {
    /// Everything the TrapGaint Client loader needs to run vanilla Minecraft
    /// with OptiFine: the OptiFine jar and a launchwrapper for its tweaker.
    ///
    /// Returns Ok(None) — never Err — when OptiFine simply isn't available for
    /// this version or the network is down, so a launch degrades to plain
    /// vanilla instead of failing.
    pub async fn prepare_optifine_for_client(
        &self,
        mc_version: &str,
        game_jar: &Path,
        log_callback: &(impl Fn(String) + Sync),
    ) -> Option<OptiFineArtifacts> {
        if self.optifine_recently_unavailable(mc_version) {
            return None;
        }

        let release = match self.fetch_optifine_release(mc_version).await {
            Ok(Some(release)) => release,
            Ok(None) => {
                log_callback(format!(
                    "[OptiFine] No OptiFine build for Minecraft {}; launching without it",
                    mc_version
                ));
                self.mark_optifine_unavailable(mc_version);
                return None;
            }
            Err(error) => {
                log_callback(format!(
                    "[OptiFine] Index unreachable ({}); launching without OptiFine",
                    error
                ));
                return None;
            }
        };

        let installer_jar = match self.download_optifine_jar(&release, log_callback).await {
            Ok(jar) => jar,
            Err(error) => {
                log_callback(format!(
                    "[OptiFine] {}; launching without OptiFine",
                    error
                ));
                return None;
            }
        };

        // The installer's deltas have to be resolved before it can go on the
        // classpath, or the game boots half-patched.
        let optifine_jar = self
            .ensure_optifine_patched_jar(&release, &installer_jar, mc_version, game_jar, log_callback)
            .await;

        let launchwrapper_jar = match self
            .ensure_optifine_launchwrapper(&release, &installer_jar, log_callback)
            .await
        {
            Ok(jar) => jar,
            Err(error) => {
                log_callback(format!(
                    "[OptiFine] {}; launching without OptiFine",
                    error
                ));
                return None;
            }
        };

        log_callback(format!(
            "[OptiFine] Ready: {}",
            release.artifact_version()
        ));
        Some(OptiFineArtifacts {
            optifine_jar,
            launchwrapper_jar,
            release,
        })
    }

    fn optifine_dir(&self) -> PathBuf {
        self.libraries_dir.join("optifine").join("OptiFine")
    }

    fn optifine_unavailable_marker(&self, mc_version: &str) -> PathBuf {
        self.optifine_dir()
            .join(format!(".unavailable-{}", mc_version))
    }

    /// Remember that this Minecraft version has no OptiFine build so the next
    /// launch skips the network round trip.
    fn mark_optifine_unavailable(&self, mc_version: &str) {
        let marker = self.optifine_unavailable_marker(mc_version);
        if let Some(parent) = marker.parent() {
            std::fs::create_dir_all(parent).ok();
        }
        std::fs::write(&marker, now_unix().to_string()).ok();
    }

    fn optifine_recently_unavailable(&self, mc_version: &str) -> bool {
        let marker = self.optifine_unavailable_marker(mc_version);
        let Ok(content) = std::fs::read_to_string(&marker) else {
            return false;
        };
        let Ok(stamp) = content.trim().parse::<u64>() else {
            return false;
        };
        if now_unix().saturating_sub(stamp) < UNAVAILABLE_TTL_SECS {
            true
        } else {
            std::fs::remove_file(&marker).ok();
            false
        }
    }

    /// Newest OptiFine build for this exact Minecraft version, or None when the
    /// index has no entry for it (snapshots, brand-new releases).
    async fn fetch_optifine_release(
        &self,
        mc_version: &str,
    ) -> Result<Option<OptiFineRelease>, String> {
        let client = downloader::create_client();
        let response = client
            .get(format!("{}/{}", BMCLAPI_OPTIFINE, mc_version))
            .send()
            .await
            .map_err(|error| format!("Failed to query OptiFine index: {}", error))?;

        if !response.status().is_success() {
            return Ok(None);
        }

        // The index answers 200 with an empty body for unknown versions.
        let entries: Vec<BmclOptiFineEntry> = match response.json().await {
            Ok(entries) => entries,
            Err(_) => return Ok(None),
        };

        Ok(pick_release(entries, mc_version))
    }

    /// Download the OptiFine installer jar for `release` and return its path.
    /// The jar doubles as the mod, so no extraction step is needed.
    async fn download_optifine_jar(
        &self,
        release: &OptiFineRelease,
        log_callback: &(impl Fn(String) + Sync),
    ) -> Result<PathBuf, String> {
        let dir = self.optifine_dir().join(release.artifact_version());
        std::fs::create_dir_all(&dir)
            .map_err(|error| format!("Failed to create OptiFine directory: {}", error))?;
        let jar = dir.join(format!("OptiFine-{}.jar", release.artifact_version()));

        // A truncated download leaves a jar without the tweaker; treat it as absent.
        if jar_contains_entry(&jar, "optifine/OptiFineTweaker.class") {
            log_callback(format!(
                "[OptiFine] Reusing OptiFine {}",
                release.artifact_version()
            ));
            return Ok(jar);
        }

        log_callback(format!(
            "[OptiFine] Downloading OptiFine {}...",
            release.artifact_version()
        ));
        let client = downloader::create_client();
        downloader::download_with_retries(
            &client,
            &downloader::DownloadTask {
                url: release.download_url(),
                path: jar.clone(),
                fallback_urls: Vec::new(),
                expected_sha1: None,
            },
            3,
        )
        .await
        .map_err(|error| format!("Failed to download OptiFine: {}", error))?;

        if !jar_contains_entry(&jar, "optifine/OptiFineTweaker.class") {
            std::fs::remove_file(&jar).ok();
            return Err(format!(
                "Downloaded OptiFine {} is not a valid installer",
                release.artifact_version()
            ));
        }

        Ok(jar)
    }

    /// Resolve the installer's `patch/` deltas into a real OptiFine library jar,
    /// which is what its own GUI installer writes and what the classpath needs.
    ///
    /// The runtime transformer inside OptiFine looks a patch up as
    /// `patch/<name>.class.xdelta`, where `<name>` is the dotted class name
    /// launchwrapper hands it, but the entries are slash-named. The two forms
    /// only agree for classes in the default package, i.e. the obfuscated ones,
    /// so on 1.16.5 the patched `Framebuffer` (obf `deg`) is applied while
    /// `com.mojang.blaze3d.platform.GLX` — one of the few classes Mojang leaves
    /// under its real name — is not, and the game dies during startup with
    /// `NoSuchMethodError: GLX.isUsingFBOs()Z`. `optifine.Patcher` applies every
    /// delta ahead of time, so nothing is left to resolve by name at runtime.
    ///
    /// Falls back to the installer jar on any failure: a half-patched OptiFine
    /// still beats refusing to launch, and versions whose classes are all
    /// obfuscated work either way.
    async fn ensure_optifine_patched_jar(
        &self,
        release: &OptiFineRelease,
        installer: &Path,
        mc_version: &str,
        game_jar: &Path,
        log_callback: &(impl Fn(String) + Sync),
    ) -> PathBuf {
        // An installer that ships no deltas is already a resolved library jar.
        if !jar_has_entry_prefix(installer, "patch/") {
            return installer.to_path_buf();
        }

        let dir = self.optifine_dir().join(release.artifact_version());
        let resolved = dir.join(format!("OptiFine-{}-mc.jar", release.artifact_version()));
        if is_resolved_optifine_jar(&resolved) {
            return resolved;
        }

        if !game_jar.exists() {
            log_callback(format!(
                "[OptiFine] Minecraft {} jar not found at {}; using the installer jar unresolved",
                mc_version,
                game_jar.display()
            ));
            return installer.to_path_buf();
        }

        let Some(java) = self.find_java_for_version(mc_version) else {
            log_callback(
                "[OptiFine] No Java found to resolve the installer; using it unresolved".to_string(),
            );
            return installer.to_path_buf();
        };

        // Write beside the destination and rename, so an interrupted run cannot
        // leave a half-written jar that the check above would accept.
        let staging = dir.join(format!("OptiFine-{}-mc.jar.part", release.artifact_version()));
        std::fs::remove_file(&staging).ok();

        log_callback(format!(
            "[OptiFine] Resolving OptiFine {} against Minecraft {}...",
            release.artifact_version(),
            mc_version
        ));

        let mut command = std::process::Command::new(&java);
        command
            .arg("-cp")
            .arg(installer)
            .arg("optifine.Patcher")
            .arg(game_jar)
            .arg(installer)
            .arg(&staging)
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::piped());
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }

        let outcome = command.output();
        match outcome {
            Ok(output) if output.status.success() => {}
            Ok(output) => {
                let detail = String::from_utf8_lossy(&output.stderr);
                let detail = detail.lines().last().unwrap_or("").trim();
                log_callback(format!(
                    "[OptiFine] Patcher failed ({}{}{}); using the installer jar unresolved",
                    output.status,
                    if detail.is_empty() { "" } else { ": " },
                    detail
                ));
                std::fs::remove_file(&staging).ok();
                return installer.to_path_buf();
            }
            Err(error) => {
                log_callback(format!(
                    "[OptiFine] Could not run the Patcher ({}); using the installer jar unresolved",
                    error
                ));
                std::fs::remove_file(&staging).ok();
                return installer.to_path_buf();
            }
        }

        if !is_resolved_optifine_jar(&staging) {
            log_callback(
                "[OptiFine] Patcher produced no usable jar; using the installer jar unresolved"
                    .to_string(),
            );
            std::fs::remove_file(&staging).ok();
            return installer.to_path_buf();
        }

        if let Err(error) = std::fs::rename(&staging, &resolved) {
            log_callback(format!(
                "[OptiFine] Could not store the resolved jar ({}); using the installer jar unresolved",
                error
            ));
            std::fs::remove_file(&staging).ok();
            return installer.to_path_buf();
        }

        log_callback(format!(
            "[OptiFine] Resolved OptiFine {} for Minecraft {}",
            release.artifact_version(),
            mc_version
        ));
        resolved
    }

    /// launchwrapper jar to boot OptiFine's tweaker with. Prefers the fork
    /// bundled inside the installer, falling back to Mojang's 1.12 release.
    async fn ensure_optifine_launchwrapper(
        &self,
        release: &OptiFineRelease,
        installer: &Path,
        log_callback: &(impl Fn(String) + Sync),
    ) -> Result<PathBuf, String> {
        let dir = self.optifine_dir().join(release.artifact_version());

        if let Some(entry_name) = bundled_launchwrapper_name(installer) {
            let leaf = entry_name
                .rsplit('/')
                .next()
                .unwrap_or(&entry_name)
                .to_string();
            let extracted = dir.join(&leaf);
            if !jar_contains_entry(&extracted, "net/minecraft/launchwrapper/Launch.class") {
                let file = std::fs::File::open(installer)
                    .map_err(|error| format!("Failed to open OptiFine jar: {}", error))?;
                let mut archive = zip::ZipArchive::new(file)
                    .map_err(|error| format!("Failed to read OptiFine jar: {}", error))?;
                let mut source = archive
                    .by_name(&entry_name)
                    .map_err(|error| format!("Failed to read {}: {}", entry_name, error))?;
                let mut bytes = Vec::new();
                std::io::Read::read_to_end(&mut source, &mut bytes)
                    .map_err(|error| format!("Failed to extract {}: {}", leaf, error))?;
                std::fs::write(&extracted, bytes)
                    .map_err(|error| format!("Failed to write {}: {}", leaf, error))?;
                log_callback(format!("[OptiFine] Extracted {}", leaf));
            }
            if jar_contains_entry(&extracted, "net/minecraft/launchwrapper/Launch.class") {
                return Ok(extracted);
            }
        }

        // Mojang's launchwrapper lives at its normal Maven coordinates so a
        // version that already declares it as a library reuses the same file.
        let fallback = self
            .libraries_dir
            .join("net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar");
        if jar_contains_entry(&fallback, "net/minecraft/launchwrapper/Launch.class") {
            return Ok(fallback);
        }

        if let Some(parent) = fallback.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| format!("Failed to create launchwrapper directory: {}", error))?;
        }
        log_callback("[OptiFine] Downloading launchwrapper 1.12...".to_string());
        let client = downloader::create_client();
        downloader::download_with_retries(
            &client,
            &downloader::DownloadTask {
                url: LAUNCHWRAPPER_FALLBACK_URL.to_string(),
                path: fallback.clone(),
                fallback_urls: Vec::new(),
                expected_sha1: None,
            },
            3,
        )
        .await
        .map_err(|error| format!("Failed to download launchwrapper: {}", error))?;

        if !jar_contains_entry(&fallback, "net/minecraft/launchwrapper/Launch.class") {
            std::fs::remove_file(&fallback).ok();
            return Err("Downloaded launchwrapper is not a valid jar".to_string());
        }
        Ok(fallback)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(mc: &str, kind: &str, patch: &str) -> BmclOptiFineEntry {
        BmclOptiFineEntry {
            mcversion: mc.to_string(),
            kind: kind.to_string(),
            patch: patch.to_string(),
        }
    }

    #[test]
    fn prefers_newest_stable_build_for_exact_version() {
        let picked = pick_release(
            vec![
                entry("1.16.5", "HD_U", "G7"),
                entry("1.16.5", "HD_U", "G8"),
                entry("1.16.5", "HD_U", "pre9"),
                entry("1.16.4", "HD_U", "G9"),
            ],
            "1.16.5",
        )
        .expect("a release for 1.16.5");

        assert_eq!(picked.artifact_version(), "1.16.5_HD_U_G8");
    }

    #[test]
    fn falls_back_to_preview_when_no_stable_build_exists() {
        let picked = pick_release(vec![entry("1.21.11", "HD_U", "pre3")], "1.21.11")
            .expect("a preview for 1.21.11");
        assert_eq!(picked.patch, "pre3");
    }

    #[test]
    fn newer_series_letter_wins_over_higher_number() {
        assert!(patch_rank("H1") > patch_rank("G9"));
    }

    #[test]
    fn returns_none_when_no_entry_matches_the_version() {
        assert!(pick_release(vec![entry("1.20.1", "HD_U", "I5")], "1.20.4").is_none());
    }

    /// Writes a zip holding `entries` (names only, empty contents) and returns it.
    fn jar_with(name: &str, entries: &[&str]) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("trapgaint-optifine-test-{}", name));
        std::fs::create_dir_all(&dir).expect("temp dir");
        let path = dir.join("OptiFine.jar");
        let file = std::fs::File::create(&path).expect("create jar");
        let mut writer = zip::ZipWriter::new(file);
        for entry in entries {
            writer
                .start_file(*entry, zip::write::FileOptions::default())
                .expect("start entry");
        }
        writer.finish().expect("finish jar");
        path
    }

    #[test]
    fn an_installer_jar_is_not_a_resolved_library() {
        // What the download actually is: the tweaker plus deltas to apply.
        let installer = jar_with(
            "installer",
            &[
                "optifine/OptiFineTweaker.class",
                "patch/deg.class.xdelta",
                "patch/com/mojang/blaze3d/platform/GLX.class.xdelta",
            ],
        );
        assert!(jar_has_entry_prefix(&installer, "patch/"));
        assert!(!is_resolved_optifine_jar(&installer));
    }

    #[test]
    fn a_patched_jar_with_no_deltas_left_is_resolved() {
        let resolved = jar_with(
            "resolved",
            &[
                "optifine/OptiFineTweaker.class",
                "deg.class",
                "com/mojang/blaze3d/platform/GLX.class",
            ],
        );
        assert!(!jar_has_entry_prefix(&resolved, "patch/"));
        assert!(is_resolved_optifine_jar(&resolved));
    }

    #[test]
    fn a_jar_without_the_tweaker_is_never_accepted() {
        // A truncated Patcher run: no deltas, but nothing to boot either.
        let broken = jar_with("broken", &["deg.class"]);
        assert!(!is_resolved_optifine_jar(&broken));
    }
}
