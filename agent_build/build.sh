#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SCRIPT_DIR"

# Keep the agent runnable by every Minecraft Java generation (1.8 through 26.x).
# Prefer an explicitly selected JDK, then the bundled Lapetus runtime used by the
# launcher, and finally the host PATH.  Never silently fall back to a failed
# compiler: a partial JAR is worse than a stopped build.
find_tool() {
    local tool="$1"
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/$tool" ]]; then
        printf '%s\n' "$JAVA_HOME/bin/$tool"
        return 0
    fi
    if [[ -n "${HOME:-}" ]]; then
        local bundled="$HOME/Library/Application Support/lapetus/runtime/java-25/Contents/Home/bin/$tool"
        if [[ -x "$bundled" ]]; then
            printf '%s\n' "$bundled"
            return 0
        fi
    fi
    command -v "$tool" 2>/dev/null || return 1
}

JAVAC="$(find_tool javac)" || {
    echo "error: javac is required (set JAVA_HOME or add javac to PATH)" >&2
    exit 1
}
JAR="$(find_tool jar)" || {
    echo "error: jar is required (set JAVA_HOME or add jar to PATH)" >&2
    exit 1
}

BYTE_BUDDY="$SCRIPT_DIR/byte-buddy-1.14.9.jar"
[[ -f "$BYTE_BUDDY" ]] || { echo "error: missing $BYTE_BUDDY" >&2; exit 1; }
for required in MANIFEST_CLIENT.MF ClientAgentLoader.java TrapGaintClientAgent.java HudMods.java NametagAgent.java CapeAnimator.java AnimatedCape.java assets trapgaint_assets nametag_assets; do
    [[ -e "$SCRIPT_DIR/$required" ]] || { echo "error: missing agent input $SCRIPT_DIR/$required" >&2; exit 1; }
done

OUTPUT_JAR="$SCRIPT_DIR/trapgaint-client-agent.jar"
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/trapgaint-client-agent.XXXXXX")"
BUILD_DIR="$WORK_DIR/classes"
STAGE_DIR="$WORK_DIR/dependency"
cleanup() { rm -rf "$WORK_DIR"; }
trap cleanup EXIT

echo "[1/3] Compiling with $JAVAC (Java 8 target)..."
# Compile in a fresh temporary tree.  Keeping old inner classes in the checked-in
# classes directory can otherwise make a later package contain code no longer
# present in the source.
mkdir -p "$BUILD_DIR"

if "$JAVAC" --help 2>&1 | grep -q -- '--release'; then
    JAVA8_FLAGS=(--release 8)
else
    JAVA8_FLAGS=(-source 8 -target 8)
fi
"$JAVAC" "${JAVA8_FLAGS[@]}" -cp "$BYTE_BUDDY" -d "$BUILD_DIR" \
    ClientAgentLoader.java TrapGaintClientAgent.java HudMods.java NametagAgent.java \
    CapeAnimator.java AnimatedCape.java

echo "[2/3] Packaging JAR..."
rm -f "$OUTPUT_JAR"
"$JAR" cfm "$OUTPUT_JAR" MANIFEST_CLIENT.MF \
    -C "$BUILD_DIR" org/trapgaint \
    -C "$SCRIPT_DIR" assets \
    -C "$SCRIPT_DIR" trapgaint_assets \
    -C "$SCRIPT_DIR" nametag_assets

# Byte Buddy is a runtime dependency of the bootstrap-loaded agent.  Copy its
# classes from the pinned dependency JAR instead of relying on stale generated
# classes left in the source tree.  Only net/bytebuddy is merged; dependency
# metadata and signatures must not replace this agent's manifest.
mkdir -p "$STAGE_DIR"
(cd "$STAGE_DIR" && "$JAR" xf "$BYTE_BUDDY")
"$JAR" uf "$OUTPUT_JAR" -C "$STAGE_DIR" net/bytebuddy

echo "[3/3] Deploying..."

# Tauri's dev watcher may copy resource files at the same time as this build.
# Replacing complete files atomically prevents a running JVM or verifier from
# observing a truncated JAR. Verify a private snapshot so a concurrent watcher
# cannot make cmp mmap a file that is being shortened underneath it.
verify_copy() {
    local source="$1"
    local destination="$2"
    local snapshot attempt
    snapshot="$(mktemp "${TMPDIR:-/tmp}/trapgaint-agent-verify.XXXXXX")"
    for attempt in 1 2 3 4 5; do
        if cp "$destination" "$snapshot" 2>/dev/null && cmp -s "$source" "$snapshot"; then
            rm -f "$snapshot"
            return 0
        fi
        sleep 0.1
    done
    rm -f "$snapshot"
    echo "error: deployment mismatch: $destination" >&2
    return 1
}

atomic_copy() {
    local source="$1"
    local destination="$2"
    local parent temporary
    parent="$(dirname "$destination")"
    mkdir -p "$parent"
    temporary="$(mktemp "$parent/.trapgaint-agent.XXXXXX")"
    if ! cp "$source" "$temporary" || ! cmp -s "$source" "$temporary"; then
        rm -f "$temporary"
        echo "error: could not stage deployment: $destination" >&2
        return 1
    fi
    if ! mv -f "$temporary" "$destination"; then
        rm -f "$temporary"
        echo "error: could not install deployment: $destination" >&2
        return 1
    fi
    verify_copy "$source" "$destination"
}

REPO_RESOURCES="$REPO_DIR/src-tauri/resources"
mkdir -p "$REPO_RESOURCES"
atomic_copy "$OUTPUT_JAR" "$REPO_RESOURCES/trapgaint-client-agent.jar"

# Keep the debug Tauri bundle and the launcher cache in sync when those
# locations are available.  The cache path is overridable for CI/non-macOS.
DEBUG_RESOURCES="$REPO_DIR/src-tauri/target/debug/resources"
if [[ -d "$REPO_DIR/src-tauri/target/debug" ]]; then
    mkdir -p "$DEBUG_RESOURCES"
    atomic_copy "$OUTPUT_JAR" "$DEBUG_RESOURCES/trapgaint-client-agent.jar"
fi
if [[ -n "${TRAPGAINT_AGENT_HOME:-}" ]]; then
    CACHE_DIR="$TRAPGAINT_AGENT_HOME"
elif [[ -n "${TRAPGAINT_HOME:-}" ]]; then
    CACHE_DIR="$TRAPGAINT_HOME/TrapGaintClient"
elif [[ -n "${HOME:-}" ]]; then
    case "$(uname -s 2>/dev/null || true)" in
        Darwin*) CACHE_DIR="$HOME/Library/Application Support/trapgaint/TrapGaintClient" ;;
        MINGW*|MSYS*|CYGWIN*) CACHE_DIR="${APPDATA:-$HOME/AppData/Roaming}/.trapgaint/TrapGaintClient" ;;
        *) CACHE_DIR="$HOME/.trapgaint/TrapGaintClient" ;;
    esac
else
    CACHE_DIR=""
fi
if [[ -n "$CACHE_DIR" ]]; then
    mkdir -p "$CACHE_DIR"
    atomic_copy "$OUTPUT_JAR" "$CACHE_DIR/trapgaint-client-agent.jar"
fi
echo "Done! $(wc -c < "$OUTPUT_JAR" | tr -d ' ') bytes"
