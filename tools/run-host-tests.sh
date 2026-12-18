#!/bin/sh
# ShareBridge host tests: compile the app sources + tests/host/HostTest.java
# against android.jar and run Share/Pull loopback scenarios on the desktop JVM.
#
# Env:
#   JAVA_HOME    JDK home (default: java/javac from PATH)
#   ANDROID_JAR  path to android.jar (default: $SDK/platforms/android-35/android.jar,
#                then $SDK/android-35/android.jar)
#   SDK          Android SDK root used to locate android.jar
set -e

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJ"

if [ -n "$JAVA_HOME" ]; then
    JAVAC="$JAVA_HOME/bin/javac"
    JAVA="$JAVA_HOME/bin/java"
else
    JAVAC="javac"
    JAVA="java"
fi

if [ -z "$ANDROID_JAR" ]; then
    for cand in "$SDK/platforms/android-35/android.jar" "$SDK/android-35/android.jar"; do
        if [ -n "$SDK" ] && [ -f "$cand" ]; then ANDROID_JAR="$cand"; break; fi
    done
fi
if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "!! android.jar not found; set ANDROID_JAR or SDK" >&2
    exit 1
fi

OUT="$PROJ/build/host-test-classes"
rm -rf "$OUT"
mkdir -p "$OUT"

echo "== javac (app + host tests)"
LIBS_CP=""
for j in "$PROJ"/libs/*.jar; do
    [ -f "$j" ] || continue
    LIBS_CP="${LIBS_CP:+$LIBS_CP:}$j"
done
if [ -z "$LIBS_CP" ]; then
    echo "!! libs/*.jar not found (vendored libadb jars are required)" >&2
    exit 1
fi

"$JAVAC" -encoding UTF-8 -nowarn -source 8 -target 8 \
    -classpath "$ANDROID_JAR:$LIBS_CP" -d "$OUT" \
    $(find app/src/main/java -name '*.java') \
    tests/host/HostTest.java tests/host/RootBrowserParseTest.java \
    tests/host/AppBundleTest.java tests/host/PrivShellTest.java \
    tests/host/DirectConfigTest.java tests/host/AdbSourceTest.java \
    tests/host/AppLogTest.java \
    tests/host/ConnectQrTest.java tests/host/MediaLibraryTest.java \
    tests/host/AiClientTest.java tests/host/AiToolsTest.java \
    tests/host/RemoteFsTest.java tests/host/TransferTuningTest.java \
    tests/host/SceneTestTest.java

echo "== run RootBrowser parse tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" RootBrowserParseTest

echo "== run PrivShell tests (no network, local sh pool)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" PrivShellTest

echo "== run AppBundle tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" AppBundleTest

echo "== run DirectConfig tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" DirectConfigTest

echo "== run AdbSource tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" AdbSourceTest

echo "== run AppLog tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" com.sharebridge.app.AppLogTest
echo "== ConnectQrTest"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" ConnectQrTest
echo "== run MediaLibrary tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" MediaLibraryTest

echo "== run AiClient tests (no network, mock payloads)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" AiClientTest
echo "== run AiTools/AiHistory tests (no network, mock payloads)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" com.sharebridge.app.AiToolsTest
echo "== run RemoteFs tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" com.sharebridge.app.RemoteFsTest
echo "== run TransferTuning tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" TransferTuningTest
echo "== run SceneTest tests (no network)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" SceneTestTest
echo "== run loopback tests (needs outbound TCP to 127.0.0.1)"
LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}" "$JAVA" -Dfile.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR:$LIBS_CP" HostTest
