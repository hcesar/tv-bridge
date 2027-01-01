#!/bin/bash
# Host test using the existing in-memory org.json containers.
set -eu
cd "$(dirname "$0")/.."
JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/android/jdk}
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$OUT" tools/schematest/org/json/*.java \
    remote/src/com/henrique/tvremote/GraphText.java tools/GraphTextTest.java
"$JAVA_HOME/bin/java" -ea -cp "$OUT" com.henrique.tvremote.GraphTextTest
