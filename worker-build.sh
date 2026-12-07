#!/bin/bash
# Generic worker build script. Runs on a farm worker VM inside the project dir.
# The farm coordinator rsyncs the project here, then runs this script.
# It builds the release APK, verifies it, and uploads it to tmpfiles.
# The project dir is the current working directory when this runs.
# Usage: worker-build.sh   (run from ~/PROJECT/)
ulimit -n 65536 2>/dev/null || true
set -u
# The script lives in the project dir; cd there so Gradle finds the build.
cd "$(dirname "$0")"
PROJECT_DIR="$(pwd)"
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export GRADLE_USER_HOME=/home/ubuntu/.gradle
export ANDROID_HOME=/home/ubuntu/tools/android-sdk
export GRADLE_OPTS="-Xmx3g -Dfile.encoding=UTF-8 -XX:+UseG1GC"
export PATH=$JAVA_HOME/bin:$PATH
GRADLE=/home/ubuntu/tools/gradle-8.7/bin/gradle
APK=app/build/outputs/apk/release/app-release.apk

echo "=== BUILD (farm worker, $(hostname)) ==="
START=$(date +%s)

echo "=== UNIT TESTS ==="
# 2.2.51: tests run on the VM now. They cannot run in the local
# sandbox (44/44 fail with NoClassDefFoundError — the sandbox
# blocks the Gradle daemon's loopback connection), but the farm
# workers have a working daemon, so the tests gate the build here.
# A failing test fails the job: no APK ships from a red build.
$GRADLE testReleaseUnitTest --max-workers=2 --console=plain -Dorg.gradle.jvmargs= -Dkotlin.daemon.enabled=true || { echo TESTS-FAILED; exit 1; }
echo "TESTS-OK"

$GRADLE assembleRelease --max-workers=2 --console=plain -Dorg.gradle.jvmargs= -Dkotlin.daemon.enabled=true || { echo BUILD-FAILED; exit 1; }
END=$(date +%s)
echo "BUILD-TIME-SECONDS: $((END-START))"

echo "=== VERIFY APK ==="
ls -lh "$APK"
sha256sum "$APK"
/home/ubuntu/tools/android-sdk/build-tools/34.0.0/aapt2 dump badging "$APK" | grep -E "package:|sdkVersion|targetSdkVersion"
$JAVA_HOME/bin/java -jar /home/ubuntu/tools/android-sdk/build-tools/34.0.0/lib/apksigner.jar verify "$APK" && echo SIGNED-OK

echo "=== TMPFILES UPLOAD ==="
for i in 1 2 3; do
  RESP=$(curl -s -F "file=@$APK" -F "expire=172800" https://tmpfiles.org/api/v1/upload)
  URL=$(echo "$RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['url'])" 2>/dev/null)
  if [ -n "$URL" ]; then echo "TMPFILES-URL: $URL"; break; fi
  echo "upload attempt $i failed, retrying..."; sleep 5
done
echo "TMPFILES-URL: ${URL:-UPLOAD-FAILED}"
echo "=== PIPELINE DONE ==="
