#!/bin/bash
set -e
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"
echo "=== Building TrapGaint Client Agent ==="
rm -rf classes/org/trapgaint
echo "[1/3] Compiling..."
/opt/homebrew/opt/openjdk@21/bin/javac -cp byte-buddy-1.14.9.jar \
    -d classes \
    ClientAgentLoader.java \
    TrapGaintClientAgent.java \
    org/trapgaint/client/agent/overlay/*.java || true

echo "[2/3] Packaging JAR..."
/opt/homebrew/opt/openjdk@21/bin/jar cfm trapgaint-client-agent.jar MANIFEST_CLIENT.MF \
    -C classes org/trapgaint \
    -C classes net/bytebuddy \
    -C classes ClientAgentLoader.class \
    -C classes TrapGaintClientAgent.class \
    -C classes TrapGaintClientAgent\$*.class \
    -C . assets 2>/dev/null || true

echo "[3/3] Done! -> trapgaint-client-agent.jar"
ls -la trapgaint-client-agent.jar
