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
#
# Every tool/path can be overridden by environment:
#   JAVA_HOME   JDK home (javac/keytool); default: PATH
#   SDK         Android SDK root; used to probe the defaults below
#   BT          build-tools dir (d8, apksigner, aapt2, zipalign)
#   FRAMEWORK   android.jar for aapt2 link / d8 --lib (resource table)
#   JAR         android.jar for the javac classpath
#   AAPT2 ZIPALIGN D8 APKSIGNER   individual tool paths
#   KS                            keystore path (default: .keys/release.jks)
#   KS_PASS KEY_PASS KEY_ALIAS    keystore/key passwords and key alias
set -e

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${SDK:-}"
BUILD="$PROJ/build"
# Keystore lives OUTSIDE build/ so repeated builds keep one signing identity;
# otherwise every rebuild is a signature change that forces an uninstall.
KS="${KS:-$PROJ/.keys/release.jks}"
# Local development password only. CI or a real release should export
# KS_PASS / KEY_PASS instead of relying on this default.
KS_PASS="${KS_PASS:-sharebridge}"
KEY_PASS="${KEY_PASS:-$KS_PASS}"
KEY_ALIAS="${KEY_ALIAS:-sb}"

# --- locate JDK tools -------------------------------------------------------
if [ -n "$JAVA_HOME" ]; then
    JAVAC="${JAVAC:-$JAVA_HOME/bin/javac}"
    KEYTOOL="${KEYTOOL:-$JAVA_HOME/bin/keytool}"
else
    JAVAC="${JAVAC:-javac}"
    KEYTOOL="${KEYTOOL:-keytool}"
fi

# --- locate SDK pieces ------------------------------------------------------
# Probe order supports both a stock SDK layout
# ($SDK/platforms/android-35, $SDK/build-tools/<ver>) and a flat download
# layout ($SDK/android-35/android.jar, $SDK/android-15/ = build-tools).
first_existing() {
    for p in "$@"; do
        if [ -n "$p" ] && [ -e "$p" ]; then echo "$p"; return 0; fi
    done
    return 1
}

if [ -z "$JAR" ] && [ -n "$SDK" ]; then
    JAR="$(first_existing "$SDK/platforms/android-35/android.jar" \
        "$SDK/android-35/android.jar" || true)"
fi
if [ -z "$FRAMEWORK" ]; then
    FRAMEWORK="$(first_existing "$JAR" \
        "$SDK/platforms/android-35/android.jar" "$SDK/android-35/android.jar" || true)"
fi
if [ -z "$BT" ] && [ -n "$SDK" ]; then
    # newest build-tools first
    for d in $(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -r); do
        BT="${d%/}"; break
    done
    if [ -z "$BT" ] && [ -x "$SDK/android-15/d8" ]; then BT="$SDK/android-15"; fi
fi
AAPT2="${AAPT2:-$(first_existing "$BT/aapt2" "$(command -v aapt2 || true)" /usr/bin/aapt2 || true)}"
ZIPALIGN="${ZIPALIGN:-$(first_existing "$BT/zipalign" "$(command -v zipalign || true)" || true)}"
D8="${D8:-$BT/d8}"
APKSIGNER="${APKSIGNER:-$BT/apksigner}"

missing=""
[ -f "$JAR" ] || missing="$missing JAR(android.jar)"
[ -f "$FRAMEWORK" ] || missing="$missing FRAMEWORK(android.jar)"
[ -x "$D8" ] || missing="$missing d8"
[ -x "$APKSIGNER" ] || missing="$missing apksigner"
[ -n "$AAPT2" ] && [ -x "$AAPT2" ] || missing="$missing aapt2"
[ -n "$ZIPALIGN" ] && [ -x "$ZIPALIGN" ] || missing="$missing zipalign"
command -v "$JAVAC" >/dev/null 2>&1 || [ -x "$JAVAC" ] || missing="$missing javac"
if [ -n "$missing" ]; then
    echo "!! missing build tools:$missing" >&2
    echo "   set SDK (and/or JAVA_HOME, BT, JAR, FRAMEWORK, AAPT2, ZIPALIGN) and retry" >&2
    exit 1
fi

cd "$PROJ"

# Vendored libadb/spake2/bcprov-subset jars (built-in wireless ADB mode).
# The code imports io.github.muntashirakon.adb, so a missing libs/ is a
# hard error with a clear message, not a javac spew.
LIBS_CP=""
LIBS_JARS=""
for j in "$PROJ"/libs/*.jar; do
    [ -f "$j" ] || continue
    LIBS_CP="${LIBS_CP:+$LIBS_CP:}$j"
    LIBS_JARS="$LIBS_JARS $j"
done
if [ -z "$LIBS_JARS" ]; then
    echo "!! libs/*.jar not found (vendored libadb jars are required)" >&2
    echo "   see libs/LICENSES.txt for source and version" >&2
    exit 1
fi

echo "== clean"
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/apk"

echo "== javac"
# Never pipe javac straight into grep: the pipeline's status would be grep's,
# so a compile failure could slip through and produce an APK with missing
# classes (this happened once with SelfTest). Capture the real exit code.
JAVAC_LOG="$BUILD/javac.log"
set +e
"$JAVAC" -encoding UTF-8 -nowarn -source 8 -target 8 -classpath "$JAR:$LIBS_CP" -d "$BUILD/classes" \
    $(find app/src/main/java -name '*.java') > "$JAVAC_LOG" 2>&1
JAVAC_STATUS=$?
set -e
grep -v -e 'bootstrap class path' -e 'obsolete' -e 'Xlint' "$JAVAC_LOG" || true
if [ "$JAVAC_STATUS" -ne 0 ]; then
    echo "!! javac failed with exit code $JAVAC_STATUS — aborting build" >&2
    exit 1
fi
for required in com/sharebridge/app/SelfTest.class com/sharebridge/app/MainActivity.class \
        com/sharebridge/app/RootShell.class com/sharebridge/app/FolderExpander.class; do
    if [ ! -f "$BUILD/classes/$required" ]; then
        echo "!! missing compiled class: $required — aborting build" >&2
        exit 1
    fi
done

echo "== aapt2 compile"
"$AAPT2" compile --dir app/src/main/res -o "$BUILD/res.zip"

echo "== aapt2 link"
"$AAPT2" link -o "$BUILD/apk/base.apk" \
    -I "$FRAMEWORK" \
    --manifest app/src/main/AndroidManifest.xml \
    --min-sdk-version 21 --target-sdk-version 30 \
    "$BUILD/res.zip"

echo "== d8"
"$D8" --min-api 21 --lib "$FRAMEWORK" --output "$BUILD/dex" \
    $(find "$BUILD/classes" -name '*.class') $LIBS_JARS

echo "== package"
cd "$BUILD/apk"
rm -rf x && mkdir x && cd x
unzip -q ../base.apk
cp ../../dex/classes*.dex .
# Native libs (spake2 JNI) for the ABIs we vendor.
if [ -d "$PROJ/libs/jni" ]; then
    mkdir -p lib
    cp -r "$PROJ/libs/jni/." lib/
fi
# -0 keeps resources.arsc and classes.dex STORED (uncompressed). Android 11+
# rejects compressed resources.arsc (INSTALL_FAILED_INVALID_APK -124), and
# zipalign -p then fixes its 4-byte alignment.
zip -q -0 -r ../unsigned.apk .
cd ..
"$ZIPALIGN" -f -p 4 unsigned.apk aligned.apk

echo "== keystore"
mkdir -p "$(dirname "$KS")"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KEY_PASS" \
      -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname 'CN=ShareBridge,OU=Local,O=Local,L=Local,S=Local,C=CN' >/dev/null 2>&1
fi

echo "== sign"
SIGN_LOG="$BUILD/apksigner.log"
set +e
"$APKSIGNER" sign --ks "$KS" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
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
"$APKSIGNER" verify --print-certs ShareBridge.apk 2>&1 | grep -E 'SHA-256 digest|DN' | head -2
