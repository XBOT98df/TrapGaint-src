use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs;

const FORGE_MAVEN_URL: &str = "https://maven.minecraftforge.net";
const FORGE_PROMOTIONS_URL: &str =
    "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json";

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct ForgeVersionInfo {
    pub id: String,
    pub mc_version: String,
    pub forge_version: String,
    pub installer_url: String,
    pub is_recommended: bool,
}

#[derive(Debug, Deserialize)]
struct ForgePromotions {
    promos: std::collections::HashMap<String, String>,
}

impl super::MinecraftLauncher {
    /// Get all available Forge versions
    pub async fn get_forge_versions(&self) -> Result<Vec<ForgeVersionInfo>, String> {
        let client = reqwest::Client::builder()
            .user_agent("MinecraftLauncher/1.0")
            .build()
            .map_err(|e| e.to_string())?;

        // Get promotions to know which versions are recommended
        let promos_response = client
            .get(FORGE_PROMOTIONS_URL)
            .send()
            .await
            .map_err(|e| format!("Failed to fetch Forge promotions: {}", e))?;

        let promotions: ForgePromotions = promos_response
            .json()
            .await
            .map_err(|e| format!("Failed to parse Forge promotions: {}", e))?;

        // Get all Forge versions from Maven metadata
        let maven_url = format!(
            "{}/net/minecraftforge/forge/maven-metadata.xml",
            FORGE_MAVEN_URL
        );
        let maven_response = client
            .get(&maven_url)
            .send()
            .await
            .map_err(|e| format!("Failed to fetch Forge versions: {}", e))?;

        let maven_text = maven_response
            .text()
            .await
            .map_err(|e| format!("Failed to read Forge versions: {}", e))?;

        // Parse XML to get versions
        let versions = self.parse_forge_maven_xml(&maven_text)?;

        // Convert to ForgeVersionInfo
        let mut forge_versions: Vec<ForgeVersionInfo> = versions
            .into_iter()
            .filter_map(|v| {
                // Version format: mcVersion-forgeVersion (e.g., "1.20.1-47.2.0")
                let parts: Vec<&str> = v.split('-').collect();
                if parts.len() >= 2 {
                    let mc_version = parts[0].to_string();
                    let forge_version = parts[1..].join("-");

                    // Check if this is a recommended version
                    let recommended_key = format!("{}-recommended", mc_version);
                    let is_recommended = promotions
                        .promos
                        .get(&recommended_key)
                        .map(|rec| rec == &forge_version)
                        .unwrap_or(false);

                    let installer_url = format!(
                        "{}/net/minecraftforge/forge/{}/forge-{}-installer.jar",
                        FORGE_MAVEN_URL, v, v
                    );

                    Some(ForgeVersionInfo {
                        id: format!("{}-forge-{}", mc_version, forge_version),
                        mc_version,
                        forge_version,
                        installer_url,
                        is_recommended,
                    })
                } else {
                    None
                }
            })
            .collect();

        // Sort by MC version (newest first), then by forge version
        forge_versions.sort_by(|a, b| {
            let mc_cmp = version_compare(&b.mc_version, &a.mc_version);
            if mc_cmp == std::cmp::Ordering::Equal {
                version_compare(&b.forge_version, &a.forge_version)
            } else {
                mc_cmp
            }
        });

        Ok(forge_versions)
    }

    /// Parse Maven metadata XML to extract versions
    fn parse_forge_maven_xml(&self, xml: &str) -> Result<Vec<String>, String> {
        let mut versions = Vec::new();
        let mut in_versions = false;

        for line in xml.lines() {
            let trimmed = line.trim();
            if trimmed.contains("<versions>") {
                in_versions = true;
            } else if trimmed.contains("</versions>") {
                in_versions = false;
            } else if in_versions && trimmed.starts_with("<version>") {
                if let Some(version) = trimmed
                    .strip_prefix("<version>")
                    .and_then(|s| s.strip_suffix("</version>"))
                {
                    versions.push(version.to_string());
                }
            }
        }

        Ok(versions)
    }

    /// Get installed Forge versions
    pub fn get_installed_forge_versions(&self) -> Result<Vec<String>, String> {
        let versions_dir = self.game_dir.join("versions");
        let instances_dir = self.game_dir.join("instances");
        let mut installed_set: HashSet<String> = HashSet::new();

        if instances_dir.exists() {
            for entry in fs::read_dir(&instances_dir).map_err(|e| e.to_string())? {
                let entry = entry.map_err(|e| e.to_string())?;
                let name = entry.file_name().to_string_lossy().to_string();

                // Forge versions contain "forge" in the name
                if name.to_lowercase().contains("forge") {
                    println!("[INFO] Found Forge instance: {}", name);
                    installed_set.insert(name);
                }
            }
        }

        if versions_dir.exists() {
            for entry in fs::read_dir(&versions_dir).map_err(|e| e.to_string())? {
                let entry = entry.map_err(|e| e.to_string())?;
                if !entry.path().is_dir() {
                    continue;
                }
                let name = entry.file_name().to_string_lossy().to_string();
                if !name.to_lowercase().contains("forge") {
                    continue;
                }
                let json_path = entry.path().join(format!("{}.json", name));
                if json_path.exists() {
                    println!("[INFO] Found Forge version: {}", name);
                    installed_set.insert(name);
                }
            }
        }

        // Include Forge profiles tracked in launcher state (covers installs before instance creation)
        if let Ok(profiles) = self.state.get_profiles() {
            for profile in profiles {
                if profile.install_stage == super::state::InstallStage::Installed
                    && profile.loader.eq_ignore_ascii_case("forge")
                    && profile.id.to_lowercase().contains("forge")
                {
                    installed_set.insert(profile.id);
                }
            }
        }

        let mut installed: Vec<String> = installed_set.into_iter().collect();

        // Sort by version (newest first)
        installed.sort_by(|a, b| version_compare(b, a));

        Ok(installed)
    }

    /// Get Forge versions available for a specific Minecraft version
    pub async fn get_forge_versions_for_mc(
        &self,
        mc_version: &str,
    ) -> Result<Vec<ForgeVersionInfo>, String> {
        let all_versions = self.get_forge_versions().await?;
        Ok(all_versions
            .into_iter()
            .filter(|v| v.mc_version == mc_version)
            .collect())
    }

    /// Install Forge for a specific Minecraft version
    pub async fn install_forge<F>(
        &self,
        forge_version: &ForgeVersionInfo,
        progress_callback: F,
    ) -> Result<String, String>
    where
        F: Fn(f32, String) + Send + Sync,
    {
        progress_callback(
            0.0,
            format!(
                "Installing Forge {} for Minecraft {}...",
                forge_version.forge_version, forge_version.mc_version
            ),
        );

        // First ensure vanilla Minecraft is installed
        let vanilla_jar = self
            .versions_dir
            .join(&forge_version.mc_version)
            .join(format!("{}.jar", forge_version.mc_version));
        if !vanilla_jar.exists() {
            return Err(format!("Minecraft {} must be installed first. Please install vanilla Minecraft {} before installing Forge.", forge_version.mc_version, forge_version.mc_version));
        }

        // Forge must use the same runtime selection rules as game launch. The old
        // Forge-only mapping incorrectly selected Java 17 for 1.20.5+ and future
        // versions, causing the installer to fall back to its GUI path.
        let installer_path = self.game_dir.join("forge-installer.jar");
        let _ = fs::remove_file(&installer_path);
        let required_java = Self::get_required_java_version(&forge_version.mc_version);
        if self
            .find_java_for_version(&forge_version.mc_version)
            .is_none()
        {
            progress_callback(
                0.04,
                format!(
                    "Java {} is required for Forge. Installing it...",
                    required_java
                ),
            );
            let java_progress = |progress: f32, status: String| {
                progress_callback(0.04 + progress.clamp(0.0, 1.0) * 0.06, status);
            };
            self.install_preferred_java_version(
                &forge_version.mc_version,
                required_java,
                &java_progress,
            )
            .await
            .map_err(|error| {
                format!(
                    "Forge needs Java {} for Minecraft {}, but it could not be installed: {}",
                    required_java, forge_version.mc_version, error
                )
            })?;
        }

        let java_path = self.find_java_for_forge(&forge_version.mc_version)?;

        // Create launcher_profiles.json if it doesn't exist (required by Forge installer)
        let profiles_path = self.game_dir.join("launcher_profiles.json");
        if !profiles_path.exists() {
            let default_profiles = serde_json::json!({
                "profiles": {},
                "selectedProfile": "",
                "clientToken": uuid::Uuid::new_v4().to_string(),
                "authenticationDatabase": {},
                "launcherVersion": {
                    "name": "custom-launcher",
                    "format": 21
                }
            });
            fs::write(
                &profiles_path,
                serde_json::to_string_pretty(&default_profiles).unwrap(),
            )
            .map_err(|e| format!("Failed to create launcher_profiles.json: {}", e))?;
            println!("Created launcher_profiles.json");
        }

        progress_callback(0.1, "Downloading Forge installer...".to_string());

        // Download Forge installer
        let client = reqwest::Client::builder()
            .user_agent("MinecraftLauncher/1.0")
            .timeout(std::time::Duration::from_secs(300))
            .build()
            .map_err(|e| e.to_string())?;

        println!(
            "Downloading Forge installer from: {}",
            forge_version.installer_url
        );

        let response = client
            .get(&forge_version.installer_url)
            .send()
            .await
            .map_err(|e| format!("Failed to download Forge installer: {}", e))?;

        if !response.status().is_success() {
            return Err(format!(
                "Failed to download Forge installer: HTTP {}",
                response.status()
            ));
        }

        let bytes = response.bytes().await.map_err(|e| e.to_string())?;
        fs::write(&installer_path, &bytes).map_err(|e| e.to_string())?;

        println!("Forge installer downloaded: {} bytes", bytes.len());

        progress_callback(
            0.3,
            "Running Forge installer (this may take a while)...".to_string(),
        );

        // Run Forge installer
        println!("Using Java: {}", java_path);
        println!("Game dir: {:?}", self.game_dir);

        // Determine if this is an old-style Forge (pre-1.13) or new-style
        // Old Forge installers don't support --installClient, they need different handling
        let mc_parts: Vec<&str> = forge_version.mc_version.split('.').collect();
        let is_old_forge = if mc_parts.len() >= 2 {
            // Check major version first - 26.x, 25.x etc are new format
            // Only 1.x versions need minor version check
            let major = mc_parts[0].parse::<u32>().unwrap_or(1);
            if major == 1 {
                // For 1.x versions, check if minor < 13 (1.12.2 and earlier)
                mc_parts[1].parse::<u32>().map(|v| v < 13).unwrap_or(false)
            } else {
                // All non-1.x versions (26.x, 25.x, etc.) are new format
                false
            }
        } else {
            false
        };

        let output = if is_old_forge {
            // Old Forge (1.12.2 and earlier) - use headless AWT mode
            println!("Using old Forge installer mode (pre-1.13)");

            let mut cmd = std::process::Command::new(&java_path);
            cmd.arg("-Djava.awt.headless=true")
                .arg("-jar")
                .arg(&installer_path)
                .current_dir(&self.game_dir)
                .env("_JAVA_OPTIONS", "");

            // On Windows, hide the console window
            #[cfg(target_os = "windows")]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x08000000;
                cmd.creation_flags(CREATE_NO_WINDOW);
            }

            println!("Running: {:?}", cmd);

            // For old installers, we need to extract and install manually
            // First, try running with no args to see if it auto-installs
            let result = cmd.output();

            if result.is_err() || !result.as_ref().unwrap().status.success() {
                // Try extracting the installer contents manually
                println!("Attempting manual extraction for old Forge...");
                self.install_old_forge_manually(&forge_version, &installer_path)
                    .await?;

                // Skip exit code check for manual installation - the install_old_forge_manually
                // function already validates success by checking the version JSON exists and
                // all libraries downloaded correctly. Jump directly to version verification.
                progress_callback(
                    1.0,
                    format!("Forge {} installed successfully!", forge_version.mc_version),
                );

                // Clean up installer
                let _ = fs::remove_file(&installer_path);

                // Find installed version name and return early
                let possible_names = vec![
                    format!(
                        "{}-forge-{}",
                        forge_version.mc_version, forge_version.forge_version
                    ),
                    format!(
                        "{}-forge{}",
                        forge_version.mc_version, forge_version.forge_version
                    ),
                    format!(
                        "forge-{}-{}",
                        forge_version.mc_version, forge_version.forge_version
                    ),
                ];

                for name in &possible_names {
                    let version_dir = self.versions_dir.join(name);
                    let json_path = version_dir.join(format!("{}.json", name));
                    if json_path.exists() {
                        // Create profile in state system
                        let profile = super::state::Profile {
                            id: name.clone(),
                            name: format!("Forge {}", forge_version.mc_version),
                            game_version: forge_version.mc_version.clone(),
                            loader: "forge".to_string(),
                            loader_version: Some(forge_version.forge_version.clone()),
                            install_stage: super::state::InstallStage::Installed,
                            java_path: None,
                            java_version: None,
                            memory_mb: None,
                            created: chrono::Utc::now(),
                            modified: chrono::Utc::now(),
                            last_played: None,
                            icon_url: None,
                            project_id: None,
                            version_id: None,
                            mod_count: None,
                        };
                        self.state.upsert_profile(&profile).ok();
                        println!("[Forge] Created profile in state: {}", name);
                        return Ok(name.clone());
                    }
                }

                return Err("Manual Forge installation completed but version files not found".to_string());
            } else {
                result.unwrap()
            }
        } else {
            // New Forge (1.13+) - use --installClient
            println!("Using new Forge installer mode (1.13+)");

            let mut cmd = std::process::Command::new(&java_path);
            cmd.arg("-jar")
                .arg(&installer_path)
                .arg("--installClient")
                .arg(&self.game_dir)
                .current_dir(&self.game_dir)
                .env("_JAVA_OPTIONS", "");

            // On Windows, hide the console window
            #[cfg(target_os = "windows")]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x08000000;
                cmd.creation_flags(CREATE_NO_WINDOW);
            }

            println!("Running: {:?}", cmd);

            cmd.output().map_err(|e| {
                let _ = fs::remove_file(&installer_path);
                format!("Failed to run Forge installer: {}", e)
            })?
        };

        let stdout = String::from_utf8_lossy(&output.stdout);
        let stderr = String::from_utf8_lossy(&output.stderr);

        println!("Forge installer stdout: {}", stdout);
        println!("Forge installer stderr: {}", stderr);
        println!("Forge installer exit code: {:?}", output.status.code());

        // Non-zero exit code means the Forge installer itself reported failure.
        // The old code ignored exit codes, relying solely on version-JSON existence —
        // but modern Forge writes the JSON early, so a non-zero exit still looks
        // "installed" while the library tree is incomplete. Fail fast here.
        if !output.status.success() {
            let _ = fs::remove_file(&installer_path);
            // Collect all errors from stderr for a readable message.
            let err_lines: Vec<&str> = stderr
                .lines()
                .filter(|l| {
                    l.to_lowercase().contains("error") || l.to_lowercase().contains("exception")
                })
                .take(5)
                .collect();
            let detail = if err_lines.is_empty() {
                format!("exit code {:?}", output.status.code())
            } else {
                err_lines.join("; ")
            };
            return Err(format!("Forge installer exited with failure: {}", detail));
        }

        // Check if installation succeeded by looking for the version folder
        // Forge creates versions with different naming patterns depending on version
        let possible_names = vec![
            format!(
                "{}-forge-{}",
                forge_version.mc_version, forge_version.forge_version
            ),
            format!(
                "{}-forge{}",
                forge_version.mc_version, forge_version.forge_version
            ),
            format!(
                "forge-{}-{}",
                forge_version.mc_version, forge_version.forge_version
            ),
            format!(
                "{}-Forge{}",
                forge_version.mc_version, forge_version.forge_version
            ),
            // Old Forge naming patterns
            format!(
                "{}-forge{}-{}",
                forge_version.mc_version, forge_version.mc_version, forge_version.forge_version
            ),
        ];

        let mut installed = false;
        let mut installed_name = String::new();

        for name in &possible_names {
            let version_dir = self.versions_dir.join(name);
            let json_path = version_dir.join(format!("{}.json", name));
            if json_path.exists() {
                installed = true;
                installed_name = name.clone();
                println!("Found installed Forge at: {:?}", version_dir);
                break;
            }
        }

        // Also scan versions directory for any new forge version
        if !installed {
            if let Ok(entries) = fs::read_dir(&self.versions_dir) {
                for entry in entries.flatten() {
                    let name = entry.file_name().to_string_lossy().to_string();
                    if (name.to_lowercase().contains("forge"))
                        && name.contains(&forge_version.mc_version)
                    {
                        let json_path = entry.path().join(format!("{}.json", name));
                        if json_path.exists() {
                            installed = true;
                            installed_name = name;
                            println!("Found installed Forge (scanned): {:?}", entry.path());
                            break;
                        }
                    }
                }
            }
        }

        // Clean up installer
        let _ = fs::remove_file(&installer_path);

        if !installed {
            // Provide more helpful error message
            let error_msg = if stderr.contains("Java") || stderr.contains("java") {
                format!("Forge installer failed - Java issue: {}", stderr)
            } else if stderr.contains("download") || stderr.contains("Download") {
                format!(
                    "Forge installer failed - Download issue. Check your internet connection: {}",
                    stderr
                )
            } else if stderr.is_empty() && stdout.is_empty() {
                "Forge installer failed silently. The installer may require a GUI. Try running the installer manually from the .minecraft folder.".to_string()
            } else if stdout.contains("Successfully") || stdout.contains("successfully") {
                // Sometimes it says success but we can't find the files
                format!("Forge installer reported success but version files not found. Check your .minecraft/versions folder. Output: {}", stdout)
            } else if is_old_forge {
                format!("Old Forge (pre-1.13) installation failed. These versions may require manual installation. Download the installer from files.minecraftforge.net and run it manually.")
            } else {
                format!(
                    "Forge installer failed:\nOutput: {}\nErrors: {}",
                    stdout, stderr
                )
            };

            return Err(error_msg);
        }

        // Create profile in state system (like Modrinth)
        let profile = super::state::Profile {
            id: installed_name.clone(),
            name: format!("Forge {}", forge_version.mc_version),
            game_version: forge_version.mc_version.clone(),
            loader: "forge".to_string(),
            loader_version: Some(forge_version.forge_version.clone()),
            install_stage: super::state::InstallStage::Installed,
            java_path: None,
            java_version: None,
            memory_mb: None,
            created: chrono::Utc::now(),
            modified: chrono::Utc::now(),
            last_played: None,
            icon_url: None,
            project_id: None,
            version_id: None,
            mod_count: None,
        };

        self.state.upsert_profile(&profile).ok();
        println!("[Forge] Created profile in state: {}", installed_name);

        progress_callback(
            1.0,
            format!("Forge {} installed successfully!", installed_name),
        );

        Ok(installed_name)
    }

    /// Manually install old Forge versions by extracting the installer
    async fn install_old_forge_manually(
        &self,
        forge_version: &ForgeVersionInfo,
        installer_path: &std::path::Path,
    ) -> Result<(), String> {
        use std::io::Read;

        println!(
            "Attempting manual installation for old Forge {}...",
            forge_version.forge_version
        );

        // Open the installer JAR as a zip
        let file = fs::File::open(installer_path)
            .map_err(|e| format!("Failed to open installer: {}", e))?;
        let mut archive = zip::ZipArchive::new(file)
            .map_err(|e| format!("Failed to read installer as zip: {}", e))?;

        // Look for install_profile.json
        let install_profile: serde_json::Value = {
            let mut profile_file = archive
                .by_name("install_profile.json")
                .map_err(|e| format!("Failed to find install_profile.json: {}", e))?;
            let mut contents = String::new();
            profile_file
                .read_to_string(&mut contents)
                .map_err(|e| format!("Failed to read install_profile.json: {}", e))?;
            serde_json::from_str(&contents)
                .map_err(|e| format!("Failed to parse install_profile.json: {}", e))?
        };

        // Get version info from install profile
        let version_info = install_profile
            .get("versionInfo")
            .ok_or("No versionInfo in install_profile.json")?;

        let version_id = version_info
            .get("id")
            .and_then(|v| v.as_str())
            .ok_or("No id in versionInfo")?;

        println!("Installing Forge version: {}", version_id);

        // Create version directory
        let version_dir = self.versions_dir.join(version_id);
        fs::create_dir_all(&version_dir)
            .map_err(|e| format!("Failed to create version directory: {}", e))?;

        // Write version JSON
        let json_path = version_dir.join(format!("{}.json", version_id));
        fs::write(
            &json_path,
            serde_json::to_string_pretty(version_info).unwrap(),
        )
        .map_err(|e| format!("Failed to write version JSON: {}", e))?;

        // Extract the forge universal jar to the correct Maven path in libraries
        // For old Forge (pre-1.13), the path format is: {mc_version}-{forge_version}-{mc_version}
        // Example: libraries/net/minecraftforge/forge/1.8.9-11.15.1.2318-1.8.9/forge-1.8.9-11.15.1.2318-1.8.9.jar
        let forge_lib_path = if forge_version.mc_version.starts_with("1.") {
            let parts: Vec<&str> = forge_version.mc_version.split('.').collect();
            // Check if major version is 1 and minor version < 13
            let is_old_forge = parts.len() >= 2
                && parts[0] == "1"
                && parts[1].parse::<u32>().map(|v| v < 13).unwrap_or(false);

            if is_old_forge {
                // Old format: mc-forge-mc
                format!(
                    "{}-{}-{}",
                    forge_version.mc_version, forge_version.forge_version, forge_version.mc_version
                )
            } else {
                // New format: mc-forge
                format!(
                    "{}-{}",
                    forge_version.mc_version, forge_version.forge_version
                )
            }
        } else {
            // Non-1.x versions (26.x, etc.) always use new format
            format!(
                "{}-{}",
                forge_version.mc_version, forge_version.forge_version
            )
        };

        let forge_lib_dir = self
            .libraries_dir
            .join("net/minecraftforge/forge")
            .join(&forge_lib_path);
        fs::create_dir_all(&forge_lib_dir)
            .map_err(|e| format!("Failed to create Forge library directory: {}", e))?;

        for i in 0..archive.len() {
            let mut file = archive.by_index(i).map_err(|e| e.to_string())?;
            let name = file.name().to_string();

            // Look for forge universal jar
            if name.contains("forge") && name.ends_with(".jar") && !name.contains("installer") {
                // Extract to the correct Maven path
                let jar_filename = std::path::Path::new(&name)
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .to_string();
                let lib_path = forge_lib_dir.join(&jar_filename);

                let mut contents = Vec::new();
                file.read_to_end(&mut contents).map_err(|e| {
                    format!("Failed to read {} from installer: {}", jar_filename, e)
                })?;
                // Write atomically: temp path then rename so a partial file never
                // survives as a valid-looking jar.
                let tmp = lib_path.with_extension("tmp_extract");
                fs::write(&tmp, &contents)
                    .and_then(|_| fs::rename(&tmp, &lib_path))
                    .map_err(|e| format!("Failed to write Forge jar {}: {}", jar_filename, e))?;
                println!("Extracted to Maven path: {:?}", lib_path);

                if jar_filename.contains("-universal") {
                    let non_universal_name = jar_filename.replace("-universal", "");
                    let non_universal_path = forge_lib_dir.join(&non_universal_name);
                    let tmp2 = non_universal_path.with_extension("tmp_extract");
                    fs::write(&tmp2, &contents)
                        .and_then(|_| fs::rename(&tmp2, &non_universal_path))
                        .map_err(|e| {
                            format!(
                                "Failed to write {} (non-universal copy): {}",
                                non_universal_name, e
                            )
                        })?;
                    println!("Also created: {:?}", non_universal_path);
                }
            }
        }

        // Download all required libraries from Maven
        println!("Downloading Forge libraries...");
        let mut failed_libraries: Vec<String> = Vec::new();
        if let Some(libraries) = version_info.get("libraries").and_then(|l| l.as_array()) {
            let client = reqwest::Client::builder()
                .user_agent("MinecraftLauncher/1.0")
                .timeout(std::time::Duration::from_secs(60))
                .build()
                .map_err(|e| e.to_string())?;

            for lib in libraries {
                // Skip server-only libraries
                if let Some(clientreq) = lib.get("clientreq") {
                    if clientreq.as_bool() == Some(false) {
                        continue;
                    }
                }

                // Old format: just "name" field with Maven coordinates
                if let Some(name) = lib.get("name").and_then(|n| n.as_str()) {
                    // Parse Maven coordinates: group:artifact:version
                    let parts: Vec<&str> = name.split(':').collect();
                    if parts.len() >= 3 {
                        let group = parts[0].replace('.', "/");
                        let artifact = parts[1];
                        let version = parts[2];

                        // Build path: group/artifact/version/artifact-version.jar
                        let jar_name = if parts.len() > 3 {
                            format!("{}-{}-{}.jar", artifact, version, parts[3])
                        } else {
                            format!("{}-{}.jar", artifact, version)
                        };

                        let lib_path = self
                            .libraries_dir
                            .join(&group)
                            .join(artifact)
                            .join(version)
                            .join(&jar_name);

                        // Re-download if missing or structurally invalid — a truncated
                        // jar left by a prior interrupted install must not be reused.
                        if lib_path.exists() && super::downloader::existing_file_ok(&lib_path, None)
                        {
                            continue;
                        }
                        if lib_path.exists() {
                            let _ = fs::remove_file(&lib_path);
                        }

                        // Create parent directory
                        if let Some(parent) = lib_path.parent() {
                            fs::create_dir_all(parent).ok();
                        }

                        // Get the Maven URL from the library or use default
                        let base_url = lib
                            .get("url")
                            .and_then(|u| u.as_str())
                            .unwrap_or("https://libraries.minecraft.net/");

                        let download_url = format!(
                            "{}{}/{}/{}/{}",
                            base_url, group, artifact, version, jar_name
                        );

                        println!("Downloading library: {} -> {}", name, download_url);

                        // Route through the shared downloader: temp+rename atomic
                        // write, retries, and fallback mirrors — the old inline
                        // fs::write left truncated jars on interrupt and reduced
                        // every failure to a println.
                        let task = super::downloader::DownloadTask {
                            url: download_url,
                            path: lib_path,
                            fallback_urls: vec![
                                format!(
                                    "https://maven.minecraftforge.net/{}/{}/{}/{}",
                                    group, artifact, version, jar_name
                                ),
                                format!(
                                    "https://libraries.minecraft.net/{}/{}/{}/{}",
                                    group, artifact, version, jar_name
                                ),
                            ],
                            expected_sha1: None,
                        };
                        match super::downloader::download_with_retries(&client, &task, 3).await {
                            Ok(()) => println!("  Downloaded: {}", jar_name),
                            Err(e) => {
                                println!("  ERROR: Could not download {}: {}", jar_name, e);
                                failed_libraries.push(jar_name.clone());
                            }
                        }
                    }
                }
            }
        }

        // Propagate download failures — the old code always returned Ok, leaving an
        // "installed-looking" version whose launch crashes with NoClassDefFoundError.
        // Remove the version JSON (written above) so the version isn't detected as
        // installed; the next attempt re-runs the full install.
        if !failed_libraries.is_empty() {
            let _ = fs::remove_file(&json_path);
            return Err(format!(
                "Forge installation incomplete: {} libraries failed to download ({}). Please check your internet connection and try again.",
                failed_libraries.len(),
                failed_libraries.join(", ")
            ));
        }

        println!("Manual Forge installation completed");
        Ok(())
    }

    /// Find Java suitable for running Forge installer
    fn find_java_for_forge(&self, mc_version: &str) -> Result<String, String> {
        let required_java = Self::get_required_java_version(mc_version);
        self.find_java_for_version(mc_version)
            .map(|path| path.to_string_lossy().to_string())
            .ok_or_else(|| {
                format!(
                    "Java {} is required for Forge on Minecraft {}.",
                    required_java, mc_version
                )
            })
    }
}

/// Compare version strings (e.g., "1.20.1" vs "1.19.4")
fn version_compare(a: &str, b: &str) -> std::cmp::Ordering {
    let parse_version = |s: &str| -> Vec<u32> {
        s.split(|c: char| !c.is_ascii_digit())
            .filter_map(|part| part.parse::<u32>().ok())
            .collect()
    };

    let a_parts = parse_version(a);
    let b_parts = parse_version(b);

    for (a_part, b_part) in a_parts.iter().zip(b_parts.iter()) {
        match a_part.cmp(b_part) {
            std::cmp::Ordering::Equal => continue,
            other => return other,
        }
    }

    a_parts.len().cmp(&b_parts.len())
}
