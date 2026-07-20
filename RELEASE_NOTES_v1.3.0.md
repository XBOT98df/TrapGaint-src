# Release Notes - TrapGaint v1.3.0

## 🐛 Critical Bug Fixes

### Forge 26.1.2 Installation Fixed
Modern Minecraft versions (26.x, 27.x, and beyond) now install Forge correctly. Previously, these versions were incorrectly detected as "old Forge" (pre-1.13) due to a version detection bug that only checked the minor version number.

**Technical Details:**
- Added proper major version check to distinguish 1.x from 26.x+ versions
- Fixed installer method selection logic
- Ensures modern Forge versions use the correct `--installClient` installation method

### Old Forge Installer Improvements
Minecraft 1.12.2 and earlier Forge installations now have proper error handling and validation.

**Technical Details:**
- Removed non-portable `ExitStatus::default()` usage
- Eliminated fake success status that bypassed validation
- Added immediate validation after manual installation
- Proper error propagation for partial installations

### UI Consistency - Install Progress Borders
Install progress animations now display corner borders consistently throughout the entire installation process, matching the launch animation styling.

**Technical Details:**
- Fixed border visibility conditions from `=== 1.0` to `>= 1.0`
- Borders now stay visible once reached instead of disappearing during progress
- Consistent visual feedback across all launcher states

## 📋 Files Changed

- `src-tauri/src/minecraft/forge.rs` - Core Forge installation logic
- `client/src/components/ui/launch-lines.tsx` - Progress line rendering
- `package.json` - Version metadata
- `src-tauri/tauri.conf.json` - Application configuration

## 🧪 Testing Recommendations

Before deploying to production, test:
1. Forge installation on Minecraft 26.1.2 (new snapshots)
2. Forge installation on Minecraft 1.12.2 (legacy)
3. Install progress UI visual consistency
4. Auto-updater functionality from v1.2.8

## 🔄 Upgrade Path

Users on v1.2.8 will be automatically notified of this update via the built-in auto-updater. The update is non-breaking and can be applied without uninstalling the previous version.

## 📦 Distribution

This release includes:
- Windows x64 installer (`.msi`)
- macOS Intel installer (`.pkg`)
- macOS Apple Silicon installer (`.pkg`)
- Auto-updater manifests (`latest.json`)
- Integrity checksums (`SHA256SUMS.txt`)

## ⚠️ Known Issues

None currently identified. This is a stable release focused on critical bug fixes.

## 🙏 Acknowledgments

- Bug reports from users attempting to install Forge on modern Minecraft versions
- Community testing and feedback

---

**Version**: 1.3.0  
**Release Date**: 2026-07-20  
**Previous Version**: 1.2.8  
**Build System**: GitHub Actions + Tauri 2.x
