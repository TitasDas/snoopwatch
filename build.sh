#!/usr/bin/env bash
# Builds SnoopWatch without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}
BT=$SDK/build-tools/36.1.0
JBR=/opt/android-studio/jbr/bin
PLATFORM=$SDK/platforms/android-36/android.jar
export PATH=$JBR:$PATH
rm -rf build && mkdir -p build/gen build/obj build/dex

$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/base.apk -I "$PLATFORM" --manifest AndroidManifest.xml \
  --java build/gen build/res.zip
$JBR/javac --release 11 -Xlint:-options -encoding UTF-8 \
  -cp "$PLATFORM" -d build/obj $(find src build/gen -name '*.java')
$BT/d8 --release --min-api 29 --lib "$PLATFORM" --output build/dex $(find build/obj -name '*.class')
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)
$BT/zipalign -f -p 4 build/unsigned.apk build/aligned.apk
KS=${KEYSTORE:-$HOME/.android/debug.keystore}
$BT/apksigner sign --ks "$KS" --ks-pass pass:android --ks-key-alias androiddebugkey \
  --key-pass pass:android --out build/snoopwatch.apk build/aligned.apk
echo "built build/snoopwatch.apk"
