#!/bin/bash
# Bridge VM build — TUNED for max performance (2 vCPU / 7.6GB).
# - Gradle daemon heap 3g (was 1.5g) — fewer GC pauses.
# - --max-workers=2 — Gradle runs 2 tasks in parallel (project caps at 1).
# - Kotlin daemon enabled — it connects fine on a real VM (unlike the sandbox),
#   so the compiler stays warm and reusable across builds.
# - G1GC + parallel GC threads for the daemon.
# - Raise the file-descriptor limit — Gradle opens a lot of files.
ulimit -n 65536 2>/dev/null || true
set -u
cd /home/ubuntu/filebridge
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export GRADLE_USER_HOME=/home/ubuntu/.gradle
export ANDROID_HOME=/home/ubuntu/tools/android-sdk
export GRADLE_OPTS="-Xmx3g -Dfile.encoding=UTF-8 -XX:+UseG1GC"
export PATH=$JAVA_HOME/bin:$PATH
GRADLE=/home/ubuntu/tools/gradle-8.7/bin/gradle
APK=app/build/outputs/apk/release/app-release.apk

echo "=== BUILD (tuned, daemon, workers=2) ==="
START=$(date +%s)
$GRADLE assembleRelease --max-workers=2 --console=plain -Dorg.gradle.jvmargs= -Dkotlin.daemon.enabled=true || { echo BUILD-FAILED; exit 1; }
END=$(date +%s)
echo "BUILD-TIME-SECONDS: $((END-START))"

echo "=== VERIFY APK ==="
ls -lh "$APK"
sha256sum "$APK"
/home/ubuntu/tools/android-sdk/build-tools/34.0.0/aapt2 dump badging "$APK" | grep -E "package:|sdkVersion|targetSdkVersion"
$JAVA_HOME/bin/java -jar /home/ubuntu/tools/android-sdk/build-tools/34.0.0/lib/apksigner.jar verify "$APK" && echo SIGNED-OK
/home/ubuntu/tools/android-sdk/build-tools/34.0.0/aapt2 dump xmltree "$APK" --file AndroidManifest.xml | grep -i "cleartext" && echo CLEARTEXT-PRESENT || echo CLEARTEXT-CHECK-DONE

echo "=== TMPFILES UPLOAD ==="
for i in 1 2 3; do
  RESP=$(curl -s -F "file=@$APK" -F "expire=172800" https://tmpfiles.org/api/v1/upload)
  URL=$(echo "$RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['url'])" 2>/dev/null)
  if [ -n "$URL" ]; then echo "TMPFILES-URL: $URL"; break; fi
  echo "upload attempt $i failed, retrying..."; sleep 5
done
echo "TMPFILES-URL: ${URL:-UPLOAD-FAILED}"
echo "=== PIPELINE DONE ==="
