#!/usr/bin/env bash
set -euo pipefail
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]] || exit 2
test -c /dev/kvm
if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${GITHUB_ACTIONS:-}" == true ]]; then
  sudo rm -rf -- /usr/share/dotnet /opt/ghc /usr/local/.ghcup
fi
sudo setfacl -m "u:$(id -un):rw" /dev/kvm || sudo chown "$(id -u)" /dev/kvm
image='system-images;android-33;google_apis;x86_64'
sdkmanager --install emulator platform-tools "$image"
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
avdmanager create avd -f -n ventry -p "$ANDROID_AVD_HOME/ventry.avd" -k "$image" --device pixel_5 <<<no
test -s "$ANDROID_AVD_HOME/ventry.avd/config.ini"
if [[ ! -s "$ANDROID_AVD_HOME/ventry.ini" ]]; then
  printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-33\n' "$ANDROID_AVD_HOME/ventry.avd" >"$ANDROID_AVD_HOME/ventry.ini"
fi
emulator -list-avds | grep -Fx ventry
sed -i '/^disk.dataPartition.size[ =]/d' "$ANDROID_AVD_HOME/ventry.avd/config.ini"
echo 'disk.dataPartition.size=1536M' >>"$ANDROID_AVD_HOME/ventry.avd/config.ini"
df -h "$ANDROID_AVD_HOME"
echo 'AVD_READY'
emulator -avd ventry -partition-size 1536 -no-metrics -no-window -no-audio -no-snapshot -no-boot-anim -gpu swiftshader -cores 2 -memory 2048 -camera-back none -camera-front none >"$RUNNER_TEMP/emulator.log" 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true' EXIT
for i in {1..80}; do
  kill -0 "$pid" || { tail -40 "$RUNNER_TEMP/emulator.log"; exit 1; }
  if timeout 4 adb shell getprop sys.boot_completed 2>/dev/null | grep -q 1; then break; fi
  sleep 3
done
test "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1
echo 'ANDROID_READY' 
adb shell input keyevent 82
for k in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$k" 0; done
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 33
adb shell wm size 720x1440
adb shell wm density 300
adb install "$RUNNER_TEMP/fixture.apk"
pkg=dev.ventry.raschet.nativev031
adb shell dumpsys package "$pkg" | grep 'versionName=' >evidence/version.txt
maestro --version
if ! timeout 300 maestro test --format JUNIT --output evidence/maestro.xml .maestro/navigation.yaml; then
  adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -2 || true
  adb shell uiautomator dump /sdcard/qa.xml && adb exec-out cat /sdcard/qa.xml > evidence/hierarchy.xml || true
  exit 1
fi
adb shell pidof "$pkg" >/dev/null
python3 .maestro/verify.py evidence/maestro.xml
