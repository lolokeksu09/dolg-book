#!/usr/bin/env bash
set -euo pipefail
# Unit-check wait control flow only. Real screen acceptance is the Native Smoke job.
source scripts/ci-ui-wait.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir -p android/build
export RASCHET_UI_PROBE=1
calls=0
mode=delayed
dump_ui() {
  calls=$((calls + 1))
  case "$mode" in
    delayed) if (( calls >= 2 )); then printf '<hierarchy>ready</hierarchy>' > android/build/native-ui.xml; else printf '<hierarchy>previous</hierarchy>' > android/build/native-ui.xml; fi ;;
    missing) printf '<hierarchy>previous</hierarchy>' > android/build/native-ui.xml ;;
    broken) return 7 ;;
    ready) printf '<hierarchy>ready</hierarchy>' > android/build/native-ui.xml ;;
  esac
}
wait_ui_text 0 ready
[[ "$calls" == 2 && "$ui_wait_count" == 1 && "$ui_wait_retries" == 1 ]]
calls=0
mode=ready
wait_ui_text 0 ready
[[ "$calls" == 1 ]]
calls=0
mode=missing
if wait_ui_text 0 ready; then echo 'Missing state unexpectedly passed' >&2; exit 1; fi
[[ "$calls" == 10 ]]
calls=0
mode=broken
printf '<hierarchy>ready</hierarchy>' > android/build/native-ui.xml
if wait_ui_text 0 ready; then echo 'Transport failure accepted stale XML' >&2; exit 1; fi
[[ "$calls" == 1 ]]
calls=0
mode=ready
RASCHET_UI_FIXED_WAITS=1 wait_ui_text 0 ready
[[ "$calls" == 1 && "$ui_wait_count" == 4 ]]
echo 'RASCHET_UI_WAIT_TEST_PASS'
