#!/usr/bin/env bash
# Preserve input order and stop on failure. Batch only fixed synthetic ASCII values
# and numeric coordinates, on the opt-in isolated debug UI lane.
ui_input_actions() {
  local mode="$1" coords="$2" value="$3"
  if [[ "${RASCHET_CI_UI_BATCH:-0}" == 1 && "${phase:-combined}" == ui &&
        "${GITHUB_ACTIONS:-}" == true && "${RASCHET_UI_PROBE:-0}" == 1 &&
        -z "${RASCHET_SIGNED_APK:-}" && "$value" =~ ^[a-zA-Z0-9._-]+$ ]]; then
    case "$mode" in
      fill|replace)
        [[ "$coords" =~ ^[0-9]+\ [0-9]+$ ]] || return 1
        if [[ "$mode" == replace ]]; then
          adb shell "input tap $coords && input keycombination 113 29 && input text $value && input keyevent 4"
        else
          adb shell "input tap $coords && input text $value && input keyevent 4"
        fi
        ;;
      text) adb shell "input text $value && input keyevent 4" ;;
      *) return 1 ;;
    esac
    return
  fi
  # Preserve the existing CLI, signed and local behavior.
  case "$mode" in
    fill|replace)
      [[ "$coords" =~ ^[0-9]+\ [0-9]+$ ]] || return 1
      adb shell input tap $coords || return 1
      if [[ "$mode" == replace ]]; then adb shell input keycombination 113 29 || return 1; fi
      ;;
    text) ;;
    *) return 1 ;;
  esac
  adb shell input text "$value" || return 1
  adb shell input keyevent 4
}
