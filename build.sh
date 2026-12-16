#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$PWD/tools/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$PWD/tools/android-sdk"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
OUT="$PWD/build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

"$BT/aapt2" compile --dir app/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/shield-unsigned.apk" -I "$ANDROID_JAR" \
  --manifest app/AndroidManifest.xml "$OUT/res.zip" \
  --java "$OUT/gen" --min-sdk-version 26 --target-sdk-version 35

javac -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR" -d "$OUT/classes" \
  $(find app/src "$OUT/gen" -name '*.java')
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

ROOT="$PWD"
cd "$OUT/dex" && zip -q ../shield-unsigned.apk classes.dex && cd "$ROOT"
"$BT/zipalign" -f 4 "$OUT/shield-unsigned.apk" "$OUT/shield-aligned.apk"

# Local prototype signing key. The password never lives in git: set
# SHIELD_KEYSTORE_PASSWORD, or let the first build generate a random one
# into .keystore-password (gitignored).
KS_PASS="${SHIELD_KEYSTORE_PASSWORD:-}"
if [ -z "$KS_PASS" ] && [ -f "$PWD/.keystore-password" ]; then
  KS_PASS="$(cat "$PWD/.keystore-password")"
fi
if [ ! -f "$PWD/prototype.keystore" ]; then
  if [ -z "$KS_PASS" ]; then
    KS_PASS="$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 24)"
    printf '%s' "$KS_PASS" > "$PWD/.keystore-password"
    chmod 600 "$PWD/.keystore-password"
  fi
  keytool -genkeypair -keystore "$PWD/prototype.keystore" \
    -alias shield -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=GOOD JOB Shield Prototype, O=Good Job Worldwide Inc, C=US" >/dev/null 2>&1
fi
if [ -z "$KS_PASS" ]; then
  echo "prototype.keystore exists but no password: set SHIELD_KEYSTORE_PASSWORD" >&2
  exit 1
fi
"$BT/apksigner" sign --ks "$PWD/prototype.keystore" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$PWD/GOOD-JOB-Shield-prototype.apk" "$OUT/shield-aligned.apk"
"$BT/apksigner" verify --print-certs "$PWD/GOOD-JOB-Shield-prototype.apk" | head -4
"$BT/aapt2" dump badging "$PWD/GOOD-JOB-Shield-prototype.apk" > "$OUT/badging.txt"; head -6 "$OUT/badging.txt"
ls -lh "$PWD/GOOD-JOB-Shield-prototype.apk"
sha256sum "$PWD/GOOD-JOB-Shield-prototype.apk"
