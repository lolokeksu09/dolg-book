#!/usr/bin/env bash
set -euo pipefail
source scripts/ci-ui-input.sh
calls=()
adb() {
  calls+=("$*")
  return "${mock_rc:-0}"
}
export GITHUB_ACTIONS=true RASCHET_UI_PROBE=1 RASCHET_CI_UI_BATCH=1
unset RASCHET_SIGNED_APK
phase=ui
ui_input_actions fill '12 34' Buyer123
[[ "${#calls[@]}" == 1 && "${calls[0]}" == 'shell input tap 12 34 && input text Buyer123 && input keyevent 4' ]]
calls=()
ui_input_actions replace '12 34' 300
[[ "${#calls[@]}" == 1 && "${calls[0]}" == 'shell input tap 12 34 && input keycombination 113 29 && input text 300 && input keyevent 4' ]]
calls=()
ui_input_actions text '' QA-Apple
[[ "${#calls[@]}" == 1 && "${calls[0]}" == 'shell input text QA-Apple && input keyevent 4' ]]
calls=()
if ui_input_actions fill '1;2 3' Buyer; then exit 1; fi
[[ "${#calls[@]}" == 0 ]]
mock_rc=7
if ui_input_actions text '' Buyer; then exit 1; else [[ "$?" == 7 ]]; fi
unset mock_rc
calls=()
RASCHET_CI_UI_BATCH=0 ui_input_actions fill '12 34' Buyer123
[[ "${#calls[@]}" == 3 && "${calls[0]}" == 'shell input tap 12 34' && "${calls[1]}" == 'shell input text Buyer123' && "${calls[2]}" == 'shell input keyevent 4' ]]
calls=()
phase=combined
ui_input_actions replace '12 34' 300
[[ "${#calls[@]}" == 4 && "${calls[1]}" == 'shell input keycombination 113 29' ]]
calls=()
phase=ui
RASCHET_UI_PROBE=0 ui_input_actions text '' Buyer
[[ "${#calls[@]}" == 2 ]]
calls=()
RASCHET_SIGNED_APK=example.apk ui_input_actions text '' Buyer
[[ "${#calls[@]}" == 2 ]]
echo RASCHET_UI_INPUT_TEST_PASS
