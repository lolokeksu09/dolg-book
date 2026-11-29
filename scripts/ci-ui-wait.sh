#!/usr/bin/env bash
# Sourced by smoke; dump_ui always retrieves a fresh hierarchy or fails.
ui_wait_count=0
ui_wait_retries=0
ui_wait_ms=0

wait_ui_text() {
  local legacy_delay="$1" target="$2" started deadline attempt
  if [[ "${RASCHET_UI_PROBE:-0}" != 1 || "${RASCHET_UI_FIXED_WAITS:-0}" == 1 ]]; then
    sleep "$legacy_delay"
    dump_ui
    return
  fi
  started=$(date +%s%3N)
  deadline=$((started + 5000))
  ui_wait_count=$((ui_wait_count + 1))
  for attempt in {1..10}; do
    # Never retry a transport/XML failure as if the screen were merely slow.
    dump_ui || return 1
    if grep -Fq -- "$target" android/build/native-ui.xml; then
      ui_wait_ms=$((ui_wait_ms + $(date +%s%3N) - started))
      return 0
    fi
    if (( $(date +%s%3N) >= deadline || attempt == 10 )); then break; fi
    ui_wait_retries=$((ui_wait_retries + 1))
    sleep 0.15
  done
  echo "Timed out waiting for UI state: $target" >&2
  return 1
}
