#!/bin/sh
# ShareBridge - Android local-network file transfer
# Copyright (C) 2026 liufan-eats-code
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program. If not, see <https://www.gnu.org/licenses/>.

# One-shot APK build for ShareBridge.
# Offline toolchain: javac + aapt2 + d8 + zipalign + apksigner.
# All SDK pieces live outside the project so the repo stays small.
set -e

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${SDK:-/data/work/sdkdl}"
BT="$SDK/android-15"
FRAMEWORK="$SDK/p30/android-11/android.jar"   # oldest resource table aapt2 can parse
JAR="$SDK/android-35/android.jar"             # newest javac classpath
KEYTOOL="/usr/lib/jvm/java-21-openjdk-arm64/bin/keytool"
BUILD="$PROJ/build"
# Keystore lives OUTSIDE build/ so repeated builds keep one signing identity;
# otherwise every rebuild is a signature change that forces an uninstall.
KS="$PROJ/.keys/release.jks"
# Local development password only. CI or a real release should export
# KS_PASS / KEY_PASS instead of relying on this default.
KS_PASS="${KS_PASS:-sharebridge}"
KEY_PASS="${KEY_PASS:-$KS_PASS}"

cd "$PROJ"

echo "== clean"
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/apk"

echo "== javac"
# Never pipe javac straight into grep: the pipeline's status would be grep's,
# so a compile failure could slip through and produce an APK with missing
# classes (this happened once with SelfTest). Capture the real exit code.
JAVAC_LOG="$BUILD/javac.log"
set +e
javac -nowarn -source 8 -target 8 -classpath "$JAR" -d "$BUILD/classes" \
    $(find app/src/main/java -name '*.java') > "$JAVAC_LOG" 2>&1
JAVAC_STATUS=$?
set -e
grep -v -e 'bootstrap class path' -e 'obsolete' -e 'Xlint' "$JAVAC_LOG" || true
if [ "$JAVAC_STATUS" -ne 0 ]; then
    echo "!! javac failed with exit code $JAVAC_STATUS — aborting build" >&2
    exit 1
fi
for required in com/sharebridge/app/SelfTest.class com/sharebridge/app/MainActivity.class; do
    if [ ! -f "$BUILD/classes/$required" ]; then
        echo "!! missing compiled class: $required — aborting build" >&2
        exit 1
    fi
done

echo "== aapt2 compile"
/usr/bin/aapt2 compile --dir app/src/main/res -o "$BUILD/res.zip"

echo "== aapt2 link"
/usr/bin/aapt2 link -o "$BUILD/apk/base.apk" \
    -I "$FRAMEWORK" \
    --manifest app/src/main/AndroidManifest.xml \
    --min-sdk-version 21 --target-sdk-version 30 \
    "$BUILD/res.zip"

echo "== d8"
"$BT/d8" --min-api 21 --lib "$FRAMEWORK" --output "$BUILD/dex" \
    $(find "$BUILD/classes" -name '*.class')

echo "== package"
cd "$BUILD/apk"
rm -rf x && mkdir x && cd x
unzip -q ../base.apk
cp ../../dex/classes.dex .
# -0 keeps resources.arsc and classes.dex STORED (uncompressed). Android 11+
# rejects compressed resources.arsc (INSTALL_FAILED_INVALID_APK -124), and
# zipalign -p then fixes its 4-byte alignment.
zip -q -0 -r ../unsigned.apk .
cd ..
zipalign -f -p 4 unsigned.apk aligned.apk

echo "== keystore"
mkdir -p "$PROJ/.keys"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass sharebridge -keypass sharebridge \
      -alias sb -keyalg RSA -keysize 2048 -validity 10000 \
      -dname 'CN=ShareBridge,OU=Local,O=Local,L=Local,S=Local,C=CN' >/dev/null 2>&1
fi

echo "== sign"
SIGN_LOG="$BUILD/apksigner.log"
set +e
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:sharebridge --key-pass pass:sharebridge \
    --min-sdk-version 21 --out ShareBridge.apk aligned.apk > "$SIGN_LOG" 2>&1
SIGN_STATUS=$?
set -e
grep -v WARNING "$SIGN_LOG" || true
if [ "$SIGN_STATUS" -ne 0 ] || [ ! -f ShareBridge.apk ]; then
    echo "!! apksigner failed with exit code $SIGN_STATUS — aborting build" >&2
    exit 1
fi

echo "== done"
ls -l "$BUILD/apk/ShareBridge.apk"
"$BT/apksigner" verify --print-certs ShareBridge.apk 2>&1 | grep -E 'SHA-256 digest|DN' | head -2