#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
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
for required in "$BYTE_BUDDY" MANIFEST_NAMETAG.MF NametagAgent.java \
        NametagAgentLoader.java CapeAnimator.java AgentJarVerifier.java nametag_assets; do
    [[ -e "$required" ]] || { echo "error: missing build input $required" >&2; exit 1; }
done

if "$JAVAC" --help 2>&1 | grep -q -- '--release'; then
    JAVA8_FLAGS=(--release 8)
else
    JAVA8_FLAGS=(-source 8 -target 8)
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/trapgaint-nametag.XXXXXX")"
cleanup() { rm -rf "$WORK_DIR"; }
trap cleanup EXIT
CLASSES="$WORK_DIR/classes"
DEPENDENCY="$WORK_DIR/dependency"
VERIFIER="$WORK_DIR/verifier"
BUILT_JAR="$WORK_DIR/trapgaint-nametag-agent.jar"
OUT="$SCRIPT_DIR/trapgaint-nametag-agent.jar"
mkdir -p "$CLASSES" "$DEPENDENCY" "$VERIFIER"

(cd "$DEPENDENCY" && "$JAR" xf "$BYTE_BUDDY")
"$JAVAC" "${JAVA8_FLAGS[@]}" -d "$VERIFIER" AgentJarVerifier.java
"$JAVAC" "${JAVA8_FLAGS[@]}" -cp "$BYTE_BUDDY" -d "$CLASSES" \
    NametagAgent.java NametagAgentLoader.java CapeAnimator.java

# NametagAgent uses Byte Buddy's shaded ASM only. Packaging the complete
# Byte Buddy API duplicates runtimes and can cause bootstrap loader collisions.
"$JAR" cfm "$BUILT_JAR" MANIFEST_NAMETAG.MF \
    -C "$CLASSES" org/trapgaint/nametag \
    -C "$DEPENDENCY" net/bytebuddy/jar/asm \
    -C "$SCRIPT_DIR" nametag_assets

unzip -tqq "$BUILT_JAR"
MANIFEST_CONTENT="$(unzip -p "$BUILT_JAR" META-INF/MANIFEST.MF | tr -d '\r')"
grep -Fqx 'Premain-Class: org.trapgaint.nametag.NametagAgentLoader' \
    <<<"$MANIFEST_CONTENT" || { echo "error: bad nametag Premain-Class" >&2; exit 1; }
grep -Fqx 'Agent-Class: org.trapgaint.nametag.NametagAgentLoader' \
    <<<"$MANIFEST_CONTENT" || { echo "error: bad nametag Agent-Class" >&2; exit 1; }
"$JAR" tf "$BUILT_JAR" | grep -Fx 'org/trapgaint/nametag/NametagAgentLoader.class' >/dev/null \
    || { echo "error: nametag loader class missing" >&2; exit 1; }
"$JAR" tf "$BUILT_JAR" | grep -Fx 'net/bytebuddy/jar/asm/ClassReader.class' >/dev/null \
    || { echo "error: ASM runtime missing" >&2; exit 1; }
FORBIDDEN_BYTE_BUDDY="$("$JAR" tf "$BUILT_JAR" \
    | awk '$0 ~ /^net\/bytebuddy\// && $0 !~ /^net\/bytebuddy\/jar\/asm(\/|$)/ { print; exit }')"
[[ -z "$FORBIDDEN_BYTE_BUDDY" ]] || {
    echo "error: non-ASM Byte Buddy entry in nametag agent: $FORBIDDEN_BYTE_BUDDY" >&2
    exit 1
}
"$JAVA" -cp "$VERIFIER" AgentJarVerifier "$BUILT_JAR" 52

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

copy_and_verify() {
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

copy_and_verify "$BUILT_JAR" "$OUT"
copy_and_verify "$OUT" "$ROOT_DIR/src-tauri/resources/trapgaint-nametag-agent.jar"
if [[ -d "$ROOT_DIR/src-tauri/target/debug" ]]; then
    copy_and_verify "$OUT" \
        "$ROOT_DIR/src-tauri/target/debug/resources/trapgaint-nametag-agent.jar"
fi

if [[ -n "${TRAPGAINT_NAMETAG_HOME:-}" ]]; then
    RUNTIME_DIR="$TRAPGAINT_NAMETAG_HOME"
elif [[ -n "${TRAPGAINT_HOME:-}" ]]; then
    RUNTIME_DIR="$TRAPGAINT_HOME/TrapGaintNametag"
elif [[ -n "${HOME:-}" ]]; then
    case "$(uname -s 2>/dev/null || true)" in
        Darwin*) RUNTIME_DIR="$HOME/Library/Application Support/trapgaint/TrapGaintNametag" ;;
        MINGW*|MSYS*|CYGWIN*) RUNTIME_DIR="${APPDATA:-$HOME/AppData/Roaming}/.trapgaint/TrapGaintNametag" ;;
        *) RUNTIME_DIR="$HOME/.trapgaint/TrapGaintNametag" ;;
    esac
else
    RUNTIME_DIR=""
fi
if [[ -n "$RUNTIME_DIR" ]]; then
    copy_and_verify "$OUT" "$RUNTIME_DIR/trapgaint-nametag-agent.jar"
fi

echo "Built, validated, and deployed $OUT ($(wc -c < "$OUT" | tr -d ' ') bytes)"
