#!/usr/bin/env bash
# Sourced only by the experimental debug smoke path on a disposable emulator.
start_ui_probe() {
  local dir=tools/ci-ui-probe/build/outputs/apk socket_name attempt
  test -s "$dir/debug/ci-ui-probe-debug.apk"
  test -s "$dir/androidTest/debug/ci-ui-probe-debug-androidTest.apk"
  adb install -r -t "$dir/debug/ci-ui-probe-debug.apk"
  adb install -r -t "$dir/androidTest/debug/ci-ui-probe-debug-androidTest.apk"
  socket_name="raschet-ci-$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
  export RASCHET_UI_PROBE_TOKEN
  RASCHET_UI_PROBE_TOKEN=$(python3 -c 'import secrets; print(secrets.token_hex(16))')
  export RASCHET_UI_PROBE_PORT
  RASCHET_UI_PROBE_PORT=$(adb forward tcp:0 "localabstract:$socket_name")
  [[ "$RASCHET_UI_PROBE_PORT" =~ ^[0-9]+$ ]]
  timeout 30m adb shell am instrument -w \
    -e class dev.ventry.raschet.ci.uiprobe.HierarchyProbeTest \
    -e probeSocket "$socket_name" -e probeToken "$RASCHET_UI_PROBE_TOKEN" \
    dev.ventry.raschet.ci.uiprobe.test/androidx.test.runner.AndroidJUnitRunner \
    >android/build/ui-probe-instrumentation.txt 2>&1 &
  UI_PROBE_PID=$!
  for attempt in {1..30}; do
    if python3 scripts/ci-ui-probe-client.py ping 2>/dev/null; then
      echo 'RASCHET_UI_PROBE_READY'
      return 0
    fi
    if ! kill -0 "$UI_PROBE_PID" 2>/dev/null; then
      cat android/build/ui-probe-instrumentation.txt >&2
      return 1
    fi
    sleep 1
  done
  echo 'UI probe did not become ready' >&2
  return 1
}

stop_ui_probe() {
  local rc=0
  if [[ -n "${UI_PROBE_PID:-}" ]]; then
    if ! python3 scripts/ci-ui-probe-client.py stop; then
      adb shell am force-stop dev.ventry.raschet.ci.uiprobe || true
      kill "$UI_PROBE_PID" 2>/dev/null || true
      rc=1
    fi
    wait "$UI_PROBE_PID" || rc=1
    grep -Eq 'RASCHET_UI_PROBE_PASS dumps=[1-9][0-9]*' android/build/ui-probe-instrumentation.txt || rc=1
    grep -Fq 'OK (1 test)' android/build/ui-probe-instrumentation.txt || rc=1
    UI_PROBE_PID=
  fi
  if [[ -n "${RASCHET_UI_PROBE_PORT:-}" ]]; then
    adb forward --remove "tcp:$RASCHET_UI_PROBE_PORT" || rc=1
    unset RASCHET_UI_PROBE_PORT RASCHET_UI_PROBE_TOKEN
  fi
  return "$rc"
}
