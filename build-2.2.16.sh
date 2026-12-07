#!/bin/bash
# Bridge 2.2.16 build pipeline: assemble + verify + unit tests + tmpfiles + QR.
# One script, one approval card. Prints everything; stops on build failure.
set -u
cd /home/hatch/workspace/filebridge
export JAVA_HOME=/home/hatch/workspace/tools/jdk17
export GRADLE_USER_HOME=/home/hatch/workspace/.gradle
export ANDROID_HOME=/home/hatch/workspace/tools/android-sdk
export GRADLE_OPTS="-Xmx1536m -Dfile.encoding=UTF-8"
export PATH=$JAVA_HOME/bin:$PATH
GRADLE=/home/hatch/workspace/tools/gradle-8.7/bin/gradle
APK=app/build/outputs/apk/release/app-release.apk

echo "=== BUILD ==="
$GRADLE assembleRelease --no-daemon --console=plain -Dorg.gradle.jvmargs= || { echo BUILD-FAILED; exit 1; }

echo "=== VERIFY APK ==="
ls -lh "$APK"
sha256sum "$APK"
/home/hatch/workspace/tools/android-sdk/build-tools/34.0.0/aapt2 dump badging "$APK" | grep -E "package:|sdkVersion|targetSdkVersion"
/home/hatch/workspace/tools/jdk17/bin/java -jar /home/hatch/workspace/tools/android-sdk/build-tools/34.0.0/lib/apksigner.jar verify "$APK" && echo SIGNED-OK
/home/hatch/workspace/tools/android-sdk/build-tools/34.0.0/aapt2 dump xmltree "$APK" --file AndroidManifest.xml | grep -i "cleartext" && echo CLEARTEXT-PRESENT || echo CLEARTEXT-CHECK-DONE

echo "=== UNIT TESTS (direct JUnit) ==="
$GRADLE compileDebugKotlin compileDebugUnitTestKotlin --no-daemon --console=plain -Dorg.gradle.jvmargs= || echo COMPILE-TESTS-FAILED
CACHE=/home/hatch/workspace/.gradle/caches/modules-2/files-2.1
find_jar() { find "$CACHE" -path "*$1*" -name "$2" 2>/dev/null | head -1; }
CP="app/build/tmp/kotlin-classes/debug:app/build/tmp/kotlin-classes/debugUnitTest"
CP="$CP:$(find_jar 9928532f12c66ad816a625b3f9984f8368ca6d2b kotlin-stdlib-1.9.24.jar)"
CP="$CP:$(find_jar 2b09627576f0989a436a00a4a54b55fa5026fb86 kotlinx-coroutines-core-jvm-1.7.3.jar)"
CP="$CP:$(find_jar 2241746853abf04073e3ab0dcd9e6729d363b313 kotlinx-serialization-json-jvm-1.6.3.jar)"
CP="$CP:$(find_jar 6b6c17d0312ba7192893adea9d52959941d0119b kotlinx-serialization-core-jvm-1.6.3.jar)"
CP="$CP:$(find_jar 8ac9e16d933b6fb43bc7f576336b8f4d7eb5ba12 junit-4.13.2.jar)"
CP="$CP:$(find_jar 42a25dc3219429f0e5d060061f71acb49bf010a0 hamcrest-core-1.3.jar)"
CP="$CP:$(find_jar 919f0dfe192fb4e063e7dacadee7f8bb9a2672a9 annotations-13.0.jar)"
CP="$CP:$(find_jar ca1349214a356cd7958651b2d5a0e1f3811a9c4b core-3.5.3.jar)"
TEST_CLASSES=$(find app/build/tmp/kotlin-classes/debugUnitTest -name "*Test.class" ! -name "*\$*" | sed 's|app/build/tmp/kotlin-classes/debugUnitTest/||; s|/|.|g; s|\.class$||')
echo "Test classes: $TEST_CLASSES"
if [ -n "$TEST_CLASSES" ]; then
  /home/hatch/workspace/tools/jdk17/bin/java -cp "$CP" org.junit.runner.JUnitCore $TEST_CLASSES 2>&1 | tail -15
else
  echo NO-TEST-CLASSES-FOUND
fi

echo "=== TMPFILES UPLOAD ==="
for i in 1 2 3; do
  RESP=$(curl -s -F "file=@$APK" -F "expire=172800" https://tmpfiles.org/api/v1/upload)
  URL=$(echo "$RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['url'])" 2>/dev/null)
  if [ -n "$URL" ]; then echo "TMPFILES-URL: $URL"; break; fi
  echo "upload attempt $i failed, retrying..."; sleep 5
done
echo "TMPFILES-URL: ${URL:-UPLOAD-FAILED}"

echo "=== QR CODE ==="
if [ -n "${URL:-}" ]; then
  mkdir -p /home/hatch/workspace/.tmp-qr
  /home/hatch/workspace/tools/jdk17/bin/java -cp /home/hatch/workspace/.gradle/caches/modules-2/files-2.1/com.google.zxing/core/3.5.3/ca1349214a356cd7958651b2d5a0e1f3811a9c4b/core-3.5.3.jar:/home/hatch/workspace/.tmp-qr MakeQr "$URL" /home/hatch/workspace/bridge-2.2.16-tmpfiles-qr.png 2>&1 || echo QR-FAILED
  ls -lh /home/hatch/workspace/bridge-2.2.16-tmpfiles-qr.png 2>/dev/null || echo QR-FILE-MISSING
fi
echo "=== PIPELINE DONE ==="
