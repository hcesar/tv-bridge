#!/bin/bash
# Host tests for the gate screens (Gate) and the remote-key abort (Abort); no device needed.
set -e
cd "$(dirname "$0")/.."
if [ -z "$JAVA_HOME" ] && [ -d "$HOME/workspace/tools/android/jdk" ]; then
  JAVA_HOME="$HOME/workspace/tools/android/jdk"
fi
[ -n "$JAVA_HOME" ] && export PATH="$JAVA_HOME/bin:$PATH"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

javac -encoding UTF-8 -d "$OUT" app/src/com/henrique/tvbridge/Gate.java \
  app/src/com/henrique/tvbridge/Abort.java tools/guardtest/com/henrique/tvbridge/GuardTest.java
java -cp "$OUT" com.henrique.tvbridge.GuardTest
