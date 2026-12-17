#!/usr/bin/env bash
# Builds the signed APK. Needs Android Build Tools 34, the platform android.jar, a JDK to run the
# tools, and a keystore. The page and the WebGPU kernels are inside the APK; the model is downloaded
# once into private files storage and never again.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
BT=${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS to Android Build Tools 34}
JAR=${ANDROID_JAR:?Set ANDROID_JAR to the platform android.jar}
KEY=${KEYSTORE_PATH:?Set KEYSTORE_PATH outside the project}
OUT=${1:-$ROOT/build/Bonsai-Room.apk}
TEMP=$(mktemp -d); trap 'rm -rf "$TEMP"' EXIT
mkdir -p "$TEMP"/{cls,dex,assets} "$(dirname "$OUT")"

fetch_aar() {
  local path=$1 hash=$2 target=$3
  curl --fail --silent --show-error --location --max-time 60 "https://dl.google.com/dl/android/maven2/$path" -o "$target"
  printf '%s  %s\n' "$hash" "$target" | sha256sum -c -
}
fetch_aar androidx/webkit/webkit/1.11.0/webkit-1.11.0.aar 4801af58afed7f7f88f5a0216d3f8cafb00473475eba44974e48f957179dd110 "$TEMP/webkit.aar"
fetch_aar androidx/core/core/1.1.0/core-1.1.0.aar 76c7cfbe596fe3c09a6983bf1c89e889299c08ac9a3b52ce5182a088d056647e "$TEMP/core.aar"
unzip -p "$TEMP/webkit.aar" classes.jar > "$TEMP/webkit.jar"
unzip -p "$TEMP/core.aar" classes.jar > "$TEMP/core.jar"
(cd "$TEMP" && unzip -oq core.jar androidx/core/util/Pair.class androidx/core/util/ObjectsCompat.class \
  && zip -q core-pair.jar androidx/core/util/Pair.class androidx/core/util/ObjectsCompat.class)
DEPS="$TEMP/webkit.jar:$TEMP/core-pair.jar"

cp "$ROOT/build/index.html" "$TEMP/assets/index.html"
cp -R "$ROOT/build/kernels" "$TEMP/assets/kernels"

"$BT/aapt2" compile --dir "$ROOT/native/res" -o "$TEMP/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest "${MANIFEST_PATH:-$ROOT/native/AndroidManifest.xml}" \
  -A "$TEMP/assets" -o "$TEMP/assets.apk" "$TEMP/res.zip"
SRC="$ROOT/native/src/dev/karim/bonsairoom"
if command -v javac >/dev/null; then
  javac --release 8 -classpath "$JAR:$DEPS" -d "$TEMP/cls" "$SRC/MainActivity.java" "$SRC/ModelStore.java" "$SRC/LoopbackServer.java"
else
  java -jar "${ECJ_JAR:?Install javac or set ECJ_JAR}" -source 8 -target 8 -bootclasspath "$JAR" \
    -classpath "$DEPS" -proc:none -d "$TEMP/cls" "$SRC/MainActivity.java" "$SRC/ModelStore.java" "$SRC/LoopbackServer.java"
fi
(cd "$TEMP/cls" && zip -q -r "$TEMP/classes.jar" .)
"$BT/d8" --release --min-api 29 --lib "$JAR" --output "$TEMP/dex" "$TEMP/classes.jar" "$TEMP/webkit.jar" "$TEMP/core-pair.jar"
(cd "$TEMP/dex" && zip -q -0 "$TEMP/assets.apk" classes.dex)
"$BT/zipalign" -f 4 "$TEMP/assets.apk" "$TEMP/aligned.apk"
"$BT/apksigner" sign --ks "$KEY" --ks-key-alias "${KEY_ALIAS:-bonsairoom}" --ks-pass env:KEYSTORE_PASSWORD \
  --key-pass env:KEY_PASSWORD --out "$OUT" "$TEMP/aligned.apk"
"$BT/apksigner" verify --verbose --print-certs "$OUT"
PERMS=$("$BT/aapt2" dump permissions "$OUT" | grep -o 'android.permission.[A-Z_]*' | sort -u | tr '\n' ' ')
echo "permissions: ${PERMS:-none}"
if [ "$PERMS" != "android.permission.INTERNET " ]; then
  echo 'Expected exactly the INTERNET permission'; exit 1
fi
echo "APK: $OUT"
ls -lh "$OUT"
