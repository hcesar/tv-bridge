#!/bin/bash
# Host tests for type_text (TextTyper and KeyMap) against a fake screen; no device needed.
set -e
cd "$(dirname "$0")/.."
if [ -z "$JAVA_HOME" ] && [ -d "$HOME/workspace/tools/android/jdk" ]; then
  JAVA_HOME="$HOME/workspace/tools/android/jdk"
fi
[ -n "$JAVA_HOME" ] && export PATH="$JAVA_HOME/bin:$PATH"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

javac -encoding UTF-8 -d "$OUT" app/src/com/henrique/tvbridge/TextTyper.java \
  app/src/com/henrique/tvbridge/KeyMap.java tools/texttest/com/henrique/tvbridge/TextTyperTest.java
java -cp "$OUT" com.henrique.tvbridge.TextTyperTest
