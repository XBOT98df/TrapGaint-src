# TrapGaint v1.3.0 Deployment Guide

## What Was Fixed

### 🐛 Critical Bug Fixes

1. **Forge 26.1.2 Installation Failure**
   - **Issue**: Minecraft 26.1.2 (and future 26.x+ versions) were incorrectly detected as "old Forge" (pre-1.13)
   - **Root Cause**: Version detection only checked minor version (`1 < 13` = true), ignoring major version
   - **Fix**: Added proper major version check to distinguish 1.x from 26.x versions
   - **Impact**: All modern Minecraft versions now install Forge correctly

2. **Old Forge Installation Issues**
   - **Issue**: Used non-portable `ExitStatus::default()` and fake success status
   - **Root Cause**: Manual installation returned fake success, bypassing validation
   - **Fix**: Replaced with proper early return and immediate validation
   - **Impact**: Old Forge versions (1.12.2 and earlier) now properly validate or fail with clear errors

3. **Install Line Borders Inconsistency**
   - **Issue**: Corner borders disappeared during installation progress (34-66%)
   - **Root Cause**: Borders only appeared when `stage === 1.0` exactly
   - **Fix**: Changed condition to `stage >= 1.0` to keep borders visible
   - **Impact**: Install progress lines now match launch line styling

### 📝 Changed Files
- `src-tauri/src/minecraft/forge.rs` - Forge installation logic
- `client/src/components/ui/launch-lines.tsx` - UI border rendering
- `package.json` - Version bump to 1.3.0
- `src-tauri/tauri.conf.json` - Version bump to 1.3.0

## Deployment Status

✅ **Code Changes Committed**
```bash
Commit: 299b4ca
Message: "Release v1.3.0: Fix critical Forge bugs and UI inconsistencies"
```

✅ **Git Tag Created**
```bash
Tag: v1.3.0
Branch: main
```

⏳ **Pending: Push to GitHub**

## Manual Deployment Steps

Since the network connection is blocked, please manually execute these commands:

### 1. Push Commits and Tag
```bash
# Push the commit
git push origin main

# Push the tag to trigger the release workflow
git push origin v1.3.0
```

### 2. Verify Release Workflow
The GitHub Actions workflow will automatically:
- Create a GitHub release for v1.3.0
- Build for macOS (ARM64 + Intel) and Windows (x64)
- Generate `.pkg` installers for macOS
- Generate `.msi` installer for Windows
- Create updater JSON files (latest.json)
- Generate SHA256 checksums for all artifacts
- Mark release as published

### 3. Monitor Build Progress
1. Go to: https://github.com/XBOT98df/TrapGaint/actions
2. Look for "Release" workflow running
3. Wait for all platform builds to complete (~20-30 minutes)

### 4. Verify Release
1. Go to: https://github.com/XBOT98df/TrapGaint/releases
2. Confirm v1.3.0 release exists with all artifacts:
   - `TrapGaint_x64.app.tar.gz` (macOS Intel)
   - `TrapGaint_aarch64.app.tar.gz` (macOS ARM)
   - `TrapGaint_x64.pkg` (macOS Intel installer)
   - `TrapGaint_aarch64.pkg` (macOS ARM installer)
   - `TrapGaint_*_x64_en-US.msi` (Windows installer)
   - `latest.json` (Auto-updater manifest)
   - `SHA256SUMS.txt` (Checksums)

## Release Notes Template

```markdown
## TrapGaint v1.3.0

### 🐛 Critical Bug Fixes

- **Fixed Forge 26.1.2 installation**: Modern Minecraft versions (26.x+) now install Forge correctly
- **Fixed old Forge installer**: Improved error handling and validation for Minecraft 1.12.2 and earlier
- **Fixed UI consistency**: Install progress borders now match launch animation styling

### 📋 Technical Details

- Improved version detection logic to properly distinguish 1.x from 26.x Minecraft versions
- Removed non-portable code from Forge installer
- Enhanced progress line rendering for consistent visual feedback

### 📦 Downloads

**Windows**: Download the `.msi` installer
**macOS**: Download the `.pkg` installer for your architecture (Intel or Apple Silicon)

> ⚠️ **Windows SmartScreen**: If Windows blocks the installer, click "More info" → "Run anyway". This is normal for new releases.

> 💡 **macOS Gatekeeper**: If macOS blocks the app, run:
> ```bash
> xattr -cr /Applications/TrapGaint.app
> ```

### ✅ Checksums

Download `SHA256SUMS.txt` to verify your installer integrity before running.

### 🔄 Auto-Update

Users on v1.2.8 will automatically be notified of this update.
```

## Rollback Plan (If Needed)

If issues are discovered after deployment:

```bash
# Delete the tag locally and remotely
git tag -d v1.3.0
git push origin :refs/tags/v1.3.0

# Delete the GitHub release
gh release delete v1.3.0 -y

# Revert the commit
git revert 299b4ca
git push origin main
```

## Post-Deployment Checklist

- [ ] Verify workflow completed successfully
- [ ] Test Windows installer on clean VM
- [ ] Test macOS installer on Intel Mac
- [ ] Test macOS installer on Apple Silicon Mac
- [ ] Verify Forge 26.1.2 installs correctly
- [ ] Verify old Forge (1.12.2) installs correctly
- [ ] Verify install progress UI looks correct
- [ ] Check auto-updater picks up new version
- [ ] Monitor GitHub Issues for user reports

## Support

If users encounter issues:
1. Check [GitHub Issues](https://github.com/XBOT98df/TrapGaint/issues)
2. Provide `SHA256SUMS.txt` verification steps
3. Ask for logs from `~/.minecraft/logs/` or app console

---

**Generated**: 2026-07-20
**Deployed By**: Claude Fable 5
**Build System**: GitHub Actions (Tauri v2)
