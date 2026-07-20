#!/usr/bin/env bash
set -euo pipefail

# Keep the historical entry point, but use the single authoritative build.  The
# old script hard-coded a Homebrew JDK, swallowed compiler errors, and produced a
# partial JAR that omitted HUD/nametag classes and runtime resources.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
exec "$SCRIPT_DIR/build.sh" "$@"
