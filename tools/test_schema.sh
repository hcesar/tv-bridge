#!/bin/bash
# Compile against the same SDK as app/build.sh. No device or downloaded test dependencies.
set -eu
cd "$(dirname "$0")/.."
JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/android/jdk}
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/workspace/tools/android/sdk}}
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
JAR="$SDK/platforms/android-34/android.jar"
# Parse the real example files and build org.json containers without an Android runtime.
python3 - > "$OUT/Examples.java" <<'PY'
import glob, json
def java(v):
    if isinstance(v, dict):
        return 'new JSONObject()' + ''.join(f'.put({java(k)}, {java(x)})' for k,x in v.items())
    if isinstance(v, list):
        return 'new JSONArray()' + ''.join(f'.put({java(x)})' for x in v)
    return json.dumps(v)
print('package com.henrique.tvbridge; import org.json.*; class Examples {')
print('static JSONObject load(String app) { switch (app) {')
for path in glob.glob('apps/*.json'):
    with open(path) as f:
        obj = json.load(f)
    assert path == 'apps/' + obj['app'] + '.json'
    print('case ' + java(obj['app']) + ': return ' + java(obj) + ';')
print('default: throw new AssertionError(app); } } }')
PY
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$JAR" -d "$OUT" $(find app/src -name '*.java')
"$JAVA_HOME/bin/javac" -cp "$OUT:$JAR" -d "$OUT" tools/schematest/org/json/*.java \
    "$OUT/Examples.java" tools/schematest/AppSchemaTest.java
"$JAVA_HOME/bin/java" -ea -cp "$OUT:$JAR" com.henrique.tvbridge.AppSchemaTest
