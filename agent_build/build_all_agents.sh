#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SCRIPT_DIR"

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
JAVA="$(find_tool java)" || {
    echo "error: java is required (set JAVA_HOME or add java to PATH)" >&2
    exit 1
}

BYTE_BUDDY="$SCRIPT_DIR/byte-buddy-1.14.9.jar"
[[ -f "$BYTE_BUDDY" ]] || { echo "error: missing $BYTE_BUDDY" >&2; exit 1; }
[[ -f "$SCRIPT_DIR/AgentJarVerifier.java" ]] \
    || { echo "error: missing $SCRIPT_DIR/AgentJarVerifier.java" >&2; exit 1; }

if "$JAVAC" --help 2>&1 | grep -q -- '--release'; then
    JAVA8_FLAGS=(--release 8)
else
    JAVA8_FLAGS=(-source 8 -target 8)
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/trapgaint-all-agents.XXXXXX")"
cleanup() { rm -rf "$WORK_DIR"; }
trap cleanup EXIT
mkdir -p "$WORK_DIR/dependency"
(cd "$WORK_DIR/dependency" && "$JAR" xf "$BYTE_BUDDY")
mkdir -p "$WORK_DIR/verifier"
"$JAVAC" "${JAVA8_FLAGS[@]}" -d "$WORK_DIR/verifier" AgentJarVerifier.java

if [[ -n "${TRAPGAINT_HOME:-}" ]]; then
    RUNTIME_ROOT="$TRAPGAINT_HOME"
elif [[ -n "${HOME:-}" ]]; then
    case "$(uname -s 2>/dev/null || true)" in
        Darwin*) RUNTIME_ROOT="$HOME/Library/Application Support/trapgaint" ;;
        MINGW*|MSYS*|CYGWIN*) RUNTIME_ROOT="${APPDATA:-$HOME/AppData/Roaming}/.trapgaint" ;;
        *) RUNTIME_ROOT="$HOME/.trapgaint" ;;
    esac
else
    RUNTIME_ROOT=""
fi

if [[ -n "${TRAPGAINT_AGENT_HOME:-}" ]]; then
    CLIENT_CACHE_DIR="$TRAPGAINT_AGENT_HOME"
elif [[ -n "$RUNTIME_ROOT" ]]; then
    CLIENT_CACHE_DIR="$RUNTIME_ROOT/TrapGaintClient"
else
    CLIENT_CACHE_DIR=""
fi
if [[ -n "$RUNTIME_ROOT" ]]; then
    CURSOR_CACHE_DIR="$RUNTIME_ROOT/DragonCursor"
    NAMETAG_CACHE_DIR="$RUNTIME_ROOT/TrapGaintNametag"
    PANORAMA_CACHE_DIR="$RUNTIME_ROOT/DragonPanorama"
else
    CURSOR_CACHE_DIR=""
    NAMETAG_CACHE_DIR=""
    PANORAMA_CACHE_DIR=""
fi

compile_agent() {
    local name="$1"
    shift
    local classes="$WORK_DIR/$name/classes"
    mkdir -p "$classes"
    "$JAVAC" "${JAVA8_FLAGS[@]}" -cp "$BYTE_BUDDY" -d "$classes" "$@"
}

merge_byte_buddy() {
    local output="$1"
    "$JAR" uf "$output" -C "$WORK_DIR/dependency" net/bytebuddy
}

merge_asm_only() {
    local output="$1"
    "$JAR" uf "$output" -C "$WORK_DIR/dependency" net/bytebuddy/jar/asm
}

verify_java8_classes() {
    local archive="$1"
    # Check every bundled class, including Byte Buddy/ASM, in one archive pass.
    "$JAVA" -cp "$WORK_DIR/verifier" AgentJarVerifier "$archive" 52
}

verify_copy() {
    local source="$1"
    local destination="$2"
    local label="$3"
    [[ -f "$destination" ]] || {
        echo "error: missing $label copy: $destination" >&2
        return 1
    }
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
    echo "error: $label deployment mismatch: $destination" >&2
    return 1
}

atomic_copy() {
    local source="$1"
    local destination="$2"
    local label="$3"
    local parent temporary
    parent="$(dirname "$destination")"
    mkdir -p "$parent"
    temporary="$(mktemp "$parent/.trapgaint-agent.XXXXXX")"
    if ! cp "$source" "$temporary" || ! cmp -s "$source" "$temporary"; then
        rm -f "$temporary"
        echo "error: could not stage $label deployment: $destination" >&2
        return 1
    fi
    if ! mv -f "$temporary" "$destination"; then
        rm -f "$temporary"
        echo "error: could not install $label deployment: $destination" >&2
        return 1
    fi
    verify_copy "$source" "$destination" "$label"
}

deploy_agent() {
    local output="$1"
    local cache_subdir="$2"
    local filename
    filename="$(basename "$output")"

    atomic_copy "$output" "$REPO_DIR/src-tauri/resources/$filename" "resource"

    if [[ -d "$REPO_DIR/src-tauri/target/debug" ]]; then
        atomic_copy "$output" "$REPO_DIR/src-tauri/target/debug/resources/$filename" \
            "debug resource"
    fi

    if [[ -n "$RUNTIME_ROOT" ]]; then
        local cache_dir="$RUNTIME_ROOT/$cache_subdir"
        atomic_copy "$output" "$cache_dir/$filename" "runtime cache"
    fi
}

verify_agent() {
    local output="$1"
    local premain="$2"
    local runtime_entry="$3"
    local cache_dir="${4:-}"
    local filename
    filename="$(basename "$output")"

    unzip -tqq "$output"
    unzip -p "$output" META-INF/MANIFEST.MF | tr -d '\r' \
        | grep -Fqx "Premain-Class: $premain" \
        || { echo "error: bad Premain-Class in $output" >&2; exit 1; }
    unzip -p "$output" META-INF/MANIFEST.MF | tr -d '\r' \
        | grep -Fqx "Agent-Class: $premain" \
        || { echo "error: bad Agent-Class in $output" >&2; exit 1; }
    # In Bash's pattern substitution, `${value//./\/}` keeps literal
    # backslashes.  Use an unescaped slash as the replacement so the binary
    # class name maps to the actual JAR entry path.
    local premain_entry="${premain//.//}.class"
    "$JAR" tf "$output" | grep -Fx "$premain_entry" >/dev/null \
        || { echo "error: Premain-Class bytecode missing from $output" >&2; exit 1; }
    "$JAR" tf "$output" | grep -Fx "$runtime_entry" >/dev/null \
        || { echo "error: instrumentation runtime missing from $output" >&2; exit 1; }
    if [[ "$runtime_entry" == "net/bytebuddy/jar/asm/ClassReader.class" ]]; then
        local forbidden_byte_buddy
        forbidden_byte_buddy="$("$JAR" tf "$output" \
            | awk '$0 ~ /^net\/bytebuddy\// && $0 !~ /^net\/bytebuddy\/jar\/asm(\/|$)/ { print; exit }')"
        if [[ -n "$forbidden_byte_buddy" ]]; then
            echo "error: ASM-only agent contains non-ASM Byte Buddy entry $forbidden_byte_buddy: $output" >&2
            exit 1
        fi
    fi
    verify_java8_classes "$output"
    cmp -s "$output" "$REPO_DIR/src-tauri/resources/$filename" \
        || { echo "error: resource deployment mismatch for $filename" >&2; exit 1; }
    if [[ -d "$REPO_DIR/src-tauri/target/debug" ]]; then
        verify_copy "$output" "$REPO_DIR/src-tauri/target/debug/resources/$filename" \
            "debug resource"
    fi
    if [[ -n "$cache_dir" ]]; then
        verify_copy "$output" "$cache_dir/$filename" "runtime cache"
    fi
}

echo "[1/5] Building client agent..."
"$SCRIPT_DIR/build.sh"

echo "[2/5] Building cursor agent..."
compile_agent cursor CursorAgentLoader.java DragonCursorAgent.java
CURSOR_JAR="$SCRIPT_DIR/dragon-cursor-agent.jar"
rm -f "$CURSOR_JAR"
"$JAR" cfm "$CURSOR_JAR" MANIFEST.MF \
    -C "$WORK_DIR/cursor/classes" org/lwjgl/dragon/cursor
merge_byte_buddy "$CURSOR_JAR"
deploy_agent "$CURSOR_JAR" DragonCursor

echo "[3/5] Building standalone nametag agent..."
# NametagAgent calls into CapeAnimator, so that source belongs in every compile
# unit that includes it, exactly as build_nametag.sh does.
compile_agent nametag NametagAgentLoader.java NametagAgent.java CapeAnimator.java
NAMETAG_JAR="$SCRIPT_DIR/trapgaint-nametag-agent.jar"
rm -f "$NAMETAG_JAR"
"$JAR" cfm "$NAMETAG_JAR" MANIFEST_NAMETAG.MF \
    -C "$WORK_DIR/nametag/classes" org/trapgaint/nametag \
    -C "$SCRIPT_DIR" nametag_assets
# Nametag uses raw ASM only. Bundling the complete Byte Buddy runtime here adds
# ~4 MB and another duplicate bootstrap package for no functional benefit.
merge_asm_only "$NAMETAG_JAR"
deploy_agent "$NAMETAG_JAR" TrapGaintNametag

echo "[4/5] Building panorama agent..."
# AgentLoader also installs NametagAgent reflectively as a compatibility
# ride-along, so both its classes and icon assets must be in this JAR.
compile_agent panorama AgentLoader.java DragonPanoramaAgent.java NametagAgent.java \
    CapeAnimator.java
PANORAMA_JAR="$SCRIPT_DIR/dragon-panorama-agent.jar"
rm -f "$PANORAMA_JAR"
"$JAR" cfm "$PANORAMA_JAR" MANIFEST_PANORAMA.MF \
    -C "$WORK_DIR/panorama/classes" org/lwjgl/dragon/panorama \
    -C "$WORK_DIR/panorama/classes" org/trapgaint/nametag \
    -C "$SCRIPT_DIR" nametag_assets
# Panorama and its nametag ride-along are raw ASM transformers as well.
merge_asm_only "$PANORAMA_JAR"
deploy_agent "$PANORAMA_JAR" DragonPanorama

echo "[5/5] Verifying and syncing agents..."
verify_agent "$SCRIPT_DIR/trapgaint-client-agent.jar" org.trapgaint.client.agent.ClientAgentLoader \
    net/bytebuddy/ByteBuddy.class "$CLIENT_CACHE_DIR"
verify_agent "$CURSOR_JAR" org.lwjgl.dragon.cursor.CursorAgentLoader \
    net/bytebuddy/ByteBuddy.class "$CURSOR_CACHE_DIR"
verify_agent "$NAMETAG_JAR" org.trapgaint.nametag.NametagAgentLoader \
    net/bytebuddy/jar/asm/ClassReader.class "$NAMETAG_CACHE_DIR"
verify_agent "$PANORAMA_JAR" org.lwjgl.dragon.panorama.AgentLoader \
    net/bytebuddy/jar/asm/ClassReader.class "$PANORAMA_CACHE_DIR"

# The skins project is not present in this repository, so its already-shaded
# release JAR cannot be rebuilt here.  Still validate the collision-critical
# packaging and keep its debug/cache copies synchronized with the bundled source.
SKINS_JAR="$REPO_DIR/src-tauri/resources/dragon-skins-agent.jar"
[[ -f "$SKINS_JAR" ]] || { echo "error: missing prebuilt skins agent $SKINS_JAR" >&2; exit 1; }
unzip -tqq "$SKINS_JAR"
unzip -p "$SKINS_JAR" META-INF/MANIFEST.MF | tr -d '\r' \
    | grep -Fqx 'Premain-Class: com.dragonclient.agent.DragonSkinsAgent' \
    || { echo "error: bad skins agent Premain-Class" >&2; exit 1; }
"$JAR" tf "$SKINS_JAR" | grep -Fx 'com/dragonclient/shaded/bytebuddy/ByteBuddy.class' >/dev/null \
    || { echo "error: skins agent is missing relocated Byte Buddy" >&2; exit 1; }
if "$JAR" tf "$SKINS_JAR" | grep '^net/bytebuddy/' >/dev/null; then
    echo "error: skins agent contains unshaded Byte Buddy and can collide with other agents" >&2
    exit 1
fi
verify_java8_classes "$SKINS_JAR"
if [[ -d "$REPO_DIR/src-tauri/target/debug" ]]; then
    atomic_copy "$SKINS_JAR" \
        "$REPO_DIR/src-tauri/target/debug/resources/dragon-skins-agent.jar" \
        "skins debug resource"
fi
if [[ -n "$RUNTIME_ROOT" ]]; then
    SKINS_CACHE="$RUNTIME_ROOT/DragonSkins"
else
    SKINS_CACHE=""
fi
if [[ -n "$SKINS_CACHE" ]]; then
    atomic_copy "$SKINS_JAR" "$SKINS_CACHE/dragon-skins-agent.jar" \
        "skins runtime cache"
fi

echo "All agent JARs built, validated, and synchronized."
shasum -a 256 \
    "$SCRIPT_DIR/trapgaint-client-agent.jar" \
    "$CURSOR_JAR" \
    "$NAMETAG_JAR" \
    "$PANORAMA_JAR" \
    "$SKINS_JAR"
