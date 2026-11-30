#!/usr/bin/env bash
# Run only on an isolated Linux CI runner; creates a fresh disposable emulator.
set -euo pipefail

expected_api=${1:?Usage: run-android-compatibility.sh 36.0|36.1|37.0 pin|none}
screen_lock=${2:?Usage: run-android-compatibility.sh 36.0|36.1|37.0 pin|none}
case "$expected_api" in
  36.0) image_api=36; expected_full=3600000 ;;
  36.1) image_api=36.1; expected_full=3600001 ;;
  37.0) image_api=37.0; expected_full=3700000 ;;
  *) echo "Unsupported runtime: $expected_api" >&2; exit 2 ;;
esac
case "$screen_lock" in
  pin|none) ;;
  *) echo "Unsupported screen lock: $screen_lock" >&2; exit 2 ;;
esac

: "${ANDROID_HOME:?Android SDK required}"
: "${RUNNER_TEMP:?An isolated CI runner is required}"
export ANDROID_SERIAL=emulator-5554
export PATH="$ANDROID_HOME/platform-tools:$PATH"
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$RUNNER_TEMP/compatibility-avds"
export ADB_VENDOR_KEYS="$ANDROID_USER_HOME/adbkey"
log_dir=${COMPAT_LOG_DIR:-$RUNNER_TEMP/android-compatibility}
apk_dir=${COMPAT_APK_DIR:-$RUNNER_TEMP/android-compatibility-apks}
tools="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-$image_api;google_apis;x86_64"
mkdir -p "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME" "$log_dir"
(cd "$apk_dir" && sha256sum --check "$log_dir/apk-sha256.txt")

# Google publishes major-only 36.0 as android-36; 36-ext* is an SDK
# extension and is NOT a 36.1 runtime. Check the exact published image.
python3 - "$image" <<'PY' | tee "$log_dir/image.txt"
import sys
import urllib.request
import xml.etree.ElementTree as ET

url = "https://dl.google.com/android/repository/sys-img/google_apis/sys-img2-4.xml"
with urllib.request.urlopen(url, timeout=60) as response:
    root = ET.fromstring(response.read())
package = next((node for node in root.iter() if node.tag.endswith("remotePackage")
                and node.get("path") == sys.argv[1]), None)
if package is None or any(node.tag.endswith("obsolete") for node in package):
    raise SystemExit(f"Exact non-obsolete image unavailable in {url}: {sys.argv[1]}")
print(f"Official repository: {url}\nImage package: {package.get('path')}")
for node in package.iter():
    if node.tag.endswith("display-name") or node.tag.endswith("url"):
        print(f"{node.tag.rsplit('}', 1)[-1]}: {node.text}")
PY

"$tools/sdkmanager" 'emulator' 'platform-tools' "$image"
adb version
grep '^Pkg.Revision' "$ANDROID_HOME/emulator/source.properties"
adb kill-server
if [[ ! -s "$ADB_VENDOR_KEYS" ]]; then adb keygen "$ADB_VENDOR_KEYS"; fi
adb start-server
"$tools/avdmanager" create avd --name compatibility --package "$image" --device pixel_6 <<< no
"$ANDROID_HOME/emulator/emulator" -list-avds | grep -Fx compatibility
sudo setfacl -m "u:$(id -un):rw" /dev/kvm

cleanup() {
  local status=$?
  trap - EXIT
  if [[ -n "${emulator_pid:-}" ]]; then
    timeout 20s adb logcat -b all -d > "$log_dir/logcat.txt" 2>&1 || true
    if (( status != 0 )); then
      timeout 20s adb shell dumpsys activity exit-info io.github.thatsfguy.meshcore.native.debug \
        > "$log_dir/exit-info.txt" 2>&1 || true
      tail -n 100 "$log_dir/emulator.txt" || true
    fi
    timeout 10s adb emu kill >/dev/null 2>&1 || true
    kill "$emulator_pid" 2>/dev/null || true
  fi
  exit "$status"
}
trap cleanup EXIT
"$ANDROID_HOME/emulator/emulator" -avd compatibility -port 5554 -memory 6144 \
  -no-window -no-audio -no-snapshot -no-boot-anim -gpu software \
  > "$log_dir/emulator.txt" 2>&1 &
emulator_pid=$!

# Protect against an adb connection arriving before Android or user storage is ready.
timeout 5m adb wait-for-device
timeout 8m bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]] && adb shell am get-started-user-state 0 | grep -q RUNNING_UNLOCKED; do sleep 3; done'
timeout 120s adb shell am wait-for-broadcast-barrier
adb shell input keyevent KEYCODE_WAKEUP
timeout 60s bash -c 'until adb shell wm dismiss-keyguard; do sleep 2; done'
if [[ "$screen_lock" == pin ]]; then
  adb shell locksettings set-pin 246810
  adb shell locksettings verify --old 246810
else
  # Fresh AVDs must have no credential; the instrumentation also asserts
  # KeyguardManager.isDeviceSecure, rather than trusting this setup command.
  adb shell locksettings clear
fi
adb shell svc power stayon true

{
  printf 'Requested runtime=%s SDK_INT_FULL=%s screenLock=%s\n' "$expected_api" "$expected_full" "$screen_lock"
  printf 'Image package=%s\n' "$image"
  for property in ro.build.version.release ro.build.version.sdk ro.build.version.sdk_minor \
    ro.build.version.security_patch ro.build.id ro.build.fingerprint; do
    printf '%s=%s\n' "$property" "$(adb shell getprop "$property" | tr -d '\r')"
  done
  printf 'PAGE_SIZE=%s\n' "$(adb shell getconf PAGE_SIZE | tr -d '\r')"
} | tee "$log_dir/runtime.txt"
adb install -t "$apk_dir/new/app.apk"
adb install -t "$apk_dir/new/test.apk"
timeout 120s adb shell am wait-for-broadcast-barrier

# This class verifies Build.VERSION.SDK_INT_FULL on-device and the actual
# credential state before checking SQLCipher/Room, Keystore and permissions.
# Merely installing a platform SDK or inspecting an extension version cannot
# establish the runtime's minor version.
run_instrumentation() {
  local test_selector=$1 result_file=$2 invocation_lock=${3:-$screen_lock}
  timeout 5m adb shell am instrument -w -r -e class "$test_selector" \
    -e expectedApi "$expected_api" -e screenLock "$invocation_lock" \
    io.github.thatsfguy.meshcore.native.debug.test/androidx.test.runner.AndroidJUnitRunner \
    | tee "$log_dir/$result_file"
  # am instrument can exit successfully even when assertions fail.
  if ! grep -Eq '^OK \([1-9][0-9]* tests?\)' "$log_dir/$result_file" \
    || grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|INSTRUMENTATION_RESULT: shortMsg=' "$log_dir/$result_file"; then
    echo "::error::Compatibility instrumentation failed for $expected_api / $screen_lock: $test_selector"
    exit 1
  fi
}
test_class=io.github.thatsfguy.meshcore.android.storage.AndroidCompatibilityTest
app_package=io.github.thatsfguy.meshcore.native.debug
adb shell pm clear "$app_package" | grep -Fx Success
run_instrumentation "$test_class#firstLaunchRealStorage" results-first-launch.txt
if [[ "$screen_lock" == none ]]; then
  adb shell locksettings set-pin 246810
  adb shell locksettings verify --old 246810
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
  run_instrumentation "$test_class#retryFirstLaunchAfterHostAddsPin" results-fresh-pin-retry.txt pin
  adb shell locksettings clear --old 246810
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
elif [[ "$expected_api" != 36.0 ]]; then
  # Only isolated supported-PIN cells have opened encrypted history to retain.
  run_instrumentation "$test_class#prepareHostCredentialTransition" results-credential-baseline.txt
  adb shell locksettings set-pin --old 246810 135790
  adb shell locksettings verify --old 135790
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
  run_instrumentation "$test_class#reopenAfterHostChangesPin" results-pin-change.txt
  adb shell locksettings clear --old 135790
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
  run_instrumentation "$test_class#blockedAfterHostRemovesPin" results-pin-removal.txt none
  # The next independent scenario clears data; no recovery claim is made.
  adb shell locksettings set-pin 246810
  adb shell locksettings verify --old 246810
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
fi
adb shell pm clear "$app_package" | grep -Fx Success
run_instrumentation "$test_class#plaintextV20UpgradeRealStorage" results-plaintext-v20.txt
if [[ "$screen_lock" == none ]]; then
  # Keep the plaintext fixture from the previous invocation. Adding a PIN must
  # let a new process retry its protected migration without deleting history.
  adb shell locksettings set-pin 246810
  adb shell locksettings verify --old 246810
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s bash -c 'until adb shell wm dismiss-keyguard; do sleep 2; done'
  run_instrumentation "$test_class#retryPlaintextV20AfterHostAddsPin" results-pin-retry.txt pin
  adb shell locksettings clear --old 246810
  adb shell input keyevent KEYCODE_WAKEUP
  timeout 60s adb shell wm dismiss-keyguard
fi

# Only this boundary starts a new install. Seed using the actual old APK,
# then replace it in place with versionCode 2, preserving its sandbox and UID.
adb uninstall "$app_package.test"
adb uninstall "$app_package"
adb install -t "$apk_dir/old/app.apk"
adb install -t "$apk_dir/old/test.apk"
run_instrumentation io.github.thatsfguy.meshcore.android.storage.LegacyInstallSeedTest results-old-seed.txt
adb shell dumpsys package "$app_package" > "$log_dir/package-before-upgrade.txt"
adb install -r -t "$apk_dir/new/app.apk"
adb install -r -t "$apk_dir/new/test.apk"
adb shell dumpsys package "$app_package" > "$log_dir/package-after-upgrade.txt"
timeout 120s adb shell am wait-for-broadcast-barrier
run_instrumentation "$test_class#installedUpgradeRealStorage" results-installed-upgrade.txt
printf 'Assertions passed Android %s / %s: exact SDK_INT_FULL=%s verified by instrumentation\n' \
  "$expected_api" "$screen_lock" "$expected_full"
for result_file in "$log_dir"/results-*.txt; do
  printf '%s: observed storage outcomes\n' "${result_file##*/}"
  grep -E 'storage outcome=|failClosed=|mode=' "$result_file" || true
done
