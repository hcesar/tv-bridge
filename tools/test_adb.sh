#!/bin/bash
# Host tests for the ADB client (no device needed). Set ADB=/path/to/adb to also
# compare the public key encoding with the official tool.
set -e
cd "$(dirname "$0")/.."
if [ -z "$JAVA_HOME" ] && [ -d "$HOME/workspace/tools/android/jdk" ]; then
  JAVA_HOME="$HOME/workspace/tools/android/jdk"
fi
[ -n "$JAVA_HOME" ] && export PATH="$JAVA_HOME/bin:$PATH"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

diff <(sed '/^package /d' app/src/com/henrique/tvbridge/AdbClient.java) \
     <(sed '/^package /d' remote/src/com/henrique/tvremote/AdbClient.java) \
  && echo "AdbClient copies are identical"

mkdir "$OUT/classes" "$OUT/keys"
javac -encoding UTF-8 -d "$OUT/classes" app/src/com/henrique/tvbridge/AdbClient.java \
  tools/adbtest/com/henrique/tvbridge/AdbClientTest.java
# IPv4 only: the fake daemon and the client talk over plain 127.0.0.1.
java -Djava.net.preferIPv4Stack=true -cp "$OUT/classes" com.henrique.tvbridge.AdbClientTest "$OUT/keys"

# adbd verifies the signature as an RSA/SHA-1 signature whose digest is the token.
openssl pkeyutl -verify -pubin -inkey "$OUT/keys/pub.pem" -in "$OUT/keys/token" \
  -sigfile "$OUT/keys/sig" -pkeyopt digest:sha1

if [ -n "$ADB" ]; then
  "$ADB" pubkey "$OUT/keys/priv.pem" | awk '{print $1}' | tr -d '\n' > "$OUT/keys/adb.pub"
  cmp "$OUT/keys/adb.pub" "$OUT/keys/android.pub"
  echo "public key matches 'adb pubkey' byte for byte"
fi

# type_text and the key mapping (also no device needed); here so CI runs them.
bash tools/test_text.sh
bash tools/test_guard.sh
