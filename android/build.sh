#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="$HOME/.local/jdk-17/Contents/Home"
SDK="$HOME/Library/Android/sdk"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
BUILD="$ROOT/build"
OUT_APK="$BUILD/KeyWake.apk"

export PATH="$JAVA_HOME/bin:$BT:/opt/homebrew/bin:$PATH"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/compiled_res"

aapt2 compile --dir "$ROOT/res" -o "$BUILD/compiled_res/res.zip"

AAPT_ARGS=(
  -I "$PLATFORM"
  --manifest "$ROOT/AndroidManifest.xml"
  --java "$BUILD/gen"
  -o "$BUILD/unsigned.apk"
)
if [ -d "$ROOT/assets" ]; then
  AAPT_ARGS+=(-A "$ROOT/assets")
fi
AAPT_ARGS+=("$BUILD/compiled_res/res.zip")
aapt2 link "${AAPT_ARGS[@]}"

find "$ROOT/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
javac -encoding UTF-8 --release 11 -classpath "$PLATFORM" -d "$BUILD/obj" @"$BUILD/sources.txt"
d8 --min-api 26 --lib "$PLATFORM" --output "$BUILD/dex" $(find "$BUILD/obj" -name "*.class")

cp "$BUILD/unsigned.apk" "$BUILD/unaligned.apk"
(cd "$BUILD/dex" && zip -q -u "$BUILD/unaligned.apk" classes.dex)
zipalign -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

KEYSTORE="$ROOT/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias keywake \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=KeyWake, OU=Dev, O=Local, L=CN, ST=CN, C=CN" >/dev/null 2>&1
fi

apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias keywake \
  --key-pass pass:android --out "$OUT_APK" "$BUILD/aligned.apk"
apksigner verify "$OUT_APK"
echo "ANDROID_BUILD_SUCCESS: $OUT_APK"

if [ "${1:-}" = "--install" ]; then
  SERIAL="$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')"
  if [ -n "$SERIAL" ]; then
    adb -s "$SERIAL" install -r "$OUT_APK"
  else
    echo "提示：未检测到 USB ADB 设备，APK 已生成于 ${OUT_APK}，可直接用 LocalSend 传至平板安装。"
  fi
fi
