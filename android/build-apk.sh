#!/usr/bin/env bash
# Video Downloader - manual build-tools pipeline, same as the family apps.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk17}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
AJ="$ANDROID_HOME/platforms/android-34/android.jar"
KEEPER="$HOME/workspace/album-keeper-android"
KS_PASS="$(sed -n 's/^Store password: //p' "$KEEPER/README-KEYSTORE.txt")"
mkdir -p build/gen build/classes build/dex
echo "[1/7] aapt2 compile"
"$BT/aapt2" compile --dir app/src/main/res -o build/res.zip
echo "[2/7] aapt2 link"
"$BT/aapt2" link -o build/unsigned.apk -I "$AJ" \
  --manifest app/src/main/AndroidManifest.xml \
  --java build/gen build/res.zip
echo "[3/7] javac"
"$JAVA_HOME/bin/javac" -source 17 -target 17 -cp "$AJ:libs/jump3r.jar" -d build/classes \
  build/gen/com/walter/videodownloader/R.java \
  app/src/main/java/com/walter/videodownloader/*.java
mkdir -p build/stub
"$JAVA_HOME/bin/javac" --patch-module java.desktop=app/src/main/java -d build/stub \
  app/src/main/java/javax/sound/sampled/AudioFormat.java
cp -r build/stub/javax build/classes/
(cd build/classes && unzip -oq ../../libs/jump3r.jar "*.class" -x "de/sciss/jump3r/lowlevel/LameDecoder.class")
(cd build/classes && "$JAVA_HOME/bin/jar" cf ../classes.jar .)
echo "[4/7] d8"
JAVA_OPTS="-Xmx768m" "$BT/d8" --release --min-api 26 --lib "$AJ" \
  --output build/dex build/classes.jar
echo "[5/7] insert dex"
cp build/unsigned.apk build/app.apk
(cd build/dex && zip -q ../app.apk classes.dex)
echo "[6/7] zipalign"
"$BT/zipalign" -f 4 build/app.apk build/aligned.apk
echo "[7/7] sign + verify"
"$BT/apksigner" sign --ks "$KEEPER/albumkeeper-release.jks" --ks-key-alias albumkeeper \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out build/video-downloader.apk build/aligned.apk
"$BT/apksigner" verify --print-certs build/video-downloader.apk
echo "DONE -> build/video-downloader.apk"
