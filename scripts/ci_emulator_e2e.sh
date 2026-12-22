#!/usr/bin/env bash
# v1.9.41 fix: reactivecircus/android-emulator-runner runs each line of its
# `script:` input in its own `sh -c`, so the inline for-loop failed with
# "Syntax error: end of file unexpected (expecting "done")" (tag run
# 50939180743). Keep the ADB shell pre-flight + gradle E2E in this one file
# and call it on a single line from the workflow.
set -e
ADB="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}/platform-tools/adb"
ready=0
for i in $(seq 1 12); do
  level=$(timeout 20 "$ADB" -s emulator-5554 shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r\n' || true)
  if [ -n "$level" ] && [ "$level" -ge 26 ] 2>/dev/null && \
     timeout 20 "$ADB" -s emulator-5554 shell pm path android >/dev/null 2>&1; then
    echo "emulator ready: API level $level"
    ready=1
    break
  fi
  echo "waiting for a responsive emulator shell (try $i, level=${level:-none})"
  sleep 5
done
if [ "$ready" != "1" ]; then
  echo "::warning::emulator ADB shell unresponsive (infra flake) - failing this attempt fast"
  exit 1
fi
chmod +x "$GITHUB_WORKSPACE/android/gradlew"
# v1.1.9: full connectedDebugAndroidTest now also runs the
# DownloadCleanerE2E delete tests (MediaStore / raw file /
# real DownloadManager download -> delete -> assert gone)
cd "$GITHUB_WORKSPACE/android"
set +e
./gradlew --no-daemon --stacktrace connectedDebugAndroidTest
rc=$?
set -e
if [ "$rc" != "0" ]; then
  # v1.9.43: gradle only prints "There were failing tests" - name the failing
  # test + assertion from the JUnit XML so the CI log shows the real cause
  python3 - <<'PY' || true
import glob, xml.etree.ElementTree as ET
files = glob.glob("app/build/outputs/androidTest-results/connected/debug/*.xml")
print("androidTest XML reports:", files)
for f in files:
    try:
        root = ET.parse(f).getroot()
    except Exception as e:
        print("cannot parse", f, e)
        continue
    for tc in root.iter("testcase"):
        for tag in ("failure", "error"):
            node = tc.find(tag)
            if node is not None:
                print("FAILED TEST:", tc.get("classname"), tc.get("name"))
                print("  message:", (node.get("message") or "")[:600])
                for line in (node.text or "").strip().splitlines()[:20]:
                    print("    " + line)
PY
  exit "$rc"
fi
