#!/usr/bin/env bash
set -euo pipefail
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
mkdir -p evidence
sdkmanager "platforms;android-35"
gradle -p android :app:assembleDebug --no-daemon --build-cache --console=plain
apks=(android/app/build/outputs/apk/debug/*.apk)
test "${#apks[@]}" -eq 1
cp "${apks[0]}" "$RUNNER_TEMP/fixture.apk"
echo "$GITHUB_SHA" > evidence/inputs.txt
sha256sum "$RUNNER_TEMP/fixture.apk" .maestro/navigation.yaml >> evidence/inputs.txt
