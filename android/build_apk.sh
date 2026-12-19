#!/usr/bin/env bash
# build_apk.sh — 不依赖 Gradle 的 APK 构建脚本：aapt2 -> javac -> d8 -> zipalign -> apksigner
# 用法: bash android/build_apk.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"          # 仓库根目录；SDK 放在 $ROOT/.android-sdk/ 或用 ANDROID_SDK 指定
SDK="${ANDROID_SDK:-$ROOT/.android-sdk}"
JDK="${JAVA_HOME:-$SDK/jdk-17.0.21.1+2}"
BT="$SDK/build-tools-34"
AJ="$SDK/android-34/android.jar"
OUT="$HERE/build/apk"
DIST="$(cd "$HERE/.." && pwd)/dist"

rm -rf "$OUT" && mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$DIST"

echo "[1/6] aapt2 compile + link"
"$BT/aapt2" compile --dir "$HERE/app/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" --manifest "$HERE/app/AndroidManifest.xml" \
    -I "$AJ" "$OUT/res.zip" --java "$OUT/gen" \
    --min-sdk-version 24 --target-sdk-version 34 --version-code 5 --version-name 1.4 --auto-add-overlay

echo "[2/6] javac"
find "$HERE/app/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JDK/bin/javac" -encoding UTF-8 -source 11 -target 11 -Xlint:-options \
    -classpath "$AJ" -d "$OUT/classes" @"$OUT/sources.txt"

echo "[3/6] d8 (dex)"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$JDK/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 24 --lib "$AJ" \
    --output "$OUT/dex" @"$OUT/classes.txt"

echo "[4/6] 把 classes.dex 打进 APK 并 zipalign"
(cd "$OUT/dex" && "$JDK/bin/jar" uf "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[5/6] 签名（首次自动生成调试 keystore：android/debug.keystore）"
KS="$HERE/debug.keystore"
if [ ! -f "$KS" ]; then
  "$JDK/bin/keytool" -genkeypair -keystore "$KS" -alias screenchip -keyalg RSA -keysize 2048 \
      -validity 10000 -storepass screenchip -keypass screenchip \
      -dname "CN=ScreenChip, OU=ScreenChip, O=ScreenChip, L=Shanghai, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-key-alias screenchip --ks-pass pass:screenchip --key-pass pass:screenchip \
    --out "$DIST/ScreenChip-v1.4.apk" "$OUT/aligned.apk"

echo "[6/6] 校验"
"$BT/apksigner" verify --verbose --print-certs "$DIST/ScreenChip-v1.4.apk" | head -8
"$BT/aapt2" dump badging "$DIST/ScreenChip-v1.4.apk" | head -6
ls -la "$DIST/ScreenChip-v1.4.apk"