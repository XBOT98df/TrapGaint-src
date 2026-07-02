#!/bin/bash
set -e
export JAVA_HOME="/Users/kelpie/Library/Application Support/lapetus/runtime/java-25/Contents/Home"
cd "$(dirname "$0")"

# Clean old compiled classes to prevent stale inner-class files
rm -rf classes/org/trapgaint

echo "[1/3] Compiling..."
# Target Java 8 bytecode (class file version 52) so the agent loads on every MC
# runtime: Java 8 (1.8-1.16.5), Java 16/17 (1.17-1.20.4), Java 21 (1.20.5+/26.x).
# Compiling for 21 produced class version 65, which crashed older runtimes with
# UnsupportedClassVersionError (fatal -javaagent failure) before the window opened.
"$JAVA_HOME/bin/javac" --release 8 -cp byte-buddy-1.14.9.jar -d classes ClientAgentLoader.java TrapGaintClientAgent.java

echo "[2/3] Packaging JAR..."
rm -f trapgaint-client-agent.jar
"$JAVA_HOME/bin/jar" cfm trapgaint-client-agent.jar MANIFEST_CLIENT.MF -C classes org/trapgaint -C classes net/bytebuddy -C . assets -C . trapgaint_assets

echo "[3/3] Deploying..."
cp trapgaint-client-agent.jar "/Users/kelpie/Library/Application Support/trapgaint/TrapGaintClient/trapgaint-client-agent.jar"
cp trapgaint-client-agent.jar "/Users/kelpie/Documents/TrapGaint/src-tauri/resources/trapgaint-client-agent.jar"
cp trapgaint-client-agent.jar "/Users/kelpie/Documents/TrapGaint/src-tauri/target/debug/resources/trapgaint-client-agent.jar"
echo "Done! $(stat -f '%z' trapgaint-client-agent.jar) bytes"
