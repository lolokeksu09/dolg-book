#!/usr/bin/env bash
set -euo pipefail
adb wait-for-device
adb reverse tcp:18444 tcp:18444
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Synthetic one-use trial code only; no real user, secret or payments.
code="$(python3 - <<'PY'
import os,json,urllib.request,ssl
from pathlib import Path
from uuid import uuid4
state=Path(os.environ["RUNNER_TEMP"])/"raschet-private-state"
token=(state/"secrets/admin-token").read_text().strip()
ctx=ssl.create_default_context(cafile=str(state/"tls/ca.pem"))
def post(path,body):
    q=urllib.request.Request("https://127.0.0.1:18443/api/v1"+path,data=json.dumps(body).encode(),headers={"Content-Type":"application/json","Authorization":"Bearer "+token})
    with urllib.request.urlopen(q,context=ctx,timeout=10) as r:return json.load(r)
token=post("/session",{})["session_token"]
sid=str(uuid4())
post("/subscriptions",{"id":sid,"customer_id":str(uuid4()),"product":"raschet"})
print(post("/subscriptions/"+sid+"/activations",{"event_id":str(uuid4()),"trial":True})["code"])
post("/session/logout",{})
PY
)"
adb shell am instrument -w -e class dev.ventry.raschet.LicensedStagingTest -e activation "$code" \
  dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/licensed-staging-test.txt"
grep -Eq 'OK \(1 test\)' "$RUNNER_TEMP/licensed-staging-test.txt"
echo RASCHET_REAL_SIGNED_ACTIVATION_LEDGER_SAFETY_PASS

# CE-02: fresh synthetic subscription, two installation identities and expiry.
# Never operate on a live Delivery state. The workflow provisions this exact CI state.
[[ "${GITHUB_ACTIONS:-}" == true && -n "${RUNNER_TEMP:-}" ]]
state="$RUNNER_TEMP/raschet-private-state"
test -f "$state/compose.env"
grep -Fxq "DELIVERY_STATE=$state" "$state/compose.env"
sid="$(python3 -c 'from uuid import uuid4; print(uuid4())')"
issue_code() {
  python3 - "$sid" "$1" <<'PY'
import os,json,ssl,sys,urllib.request
from pathlib import Path
from uuid import uuid4
sid=sys.argv[1]
trial=sys.argv[2]=="trial"
assert sys.argv[2] in ("trial","transfer")
state=Path(os.environ["RUNNER_TEMP"])/"raschet-private-state"
ctx=ssl.create_default_context(cafile=str(state/"tls/ca.pem"))
def post(path,token,body):
    q=urllib.request.Request("https://127.0.0.1:18443/api/v1"+path,data=json.dumps(body).encode(),headers={"Content-Type":"application/json","Authorization":"Bearer "+token})
    with urllib.request.urlopen(q,context=ctx,timeout=10) as r:return json.load(r)
token=post("/session",(state/"secrets/admin-token").read_text().strip(),{})["session_token"]
try:
    if trial:
        post("/subscriptions",token,{"id":sid,"customer_id":str(uuid4()),"product":"raschet"})
    print(post("/subscriptions/"+sid+"/activations",token,{"event_id":str(uuid4()),"trial":trial})["code"])
finally:
    post("/session/logout",token,{})
PY
}
transfer_phase() {
  local phase="$1" code="${2:-}" log="$RUNNER_TEMP/raschet-transfer-$1.txt"
  local args=(-w -e class "dev.ventry.raschet.TransferStagingTest#$phase" -e subscription "$sid")
  if [[ -n "$code" ]]; then
    echo "::add-mask::$code"
    args+=(-e activation "$code")
  fi
  adb shell am instrument "${args[@]}" dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
  grep -Eq 'OK \(1 test\)' "$log"
}
transfer_phase prepareOldInstallation "$(issue_code trial)"
transfer_phase transferToNewInstallation "$(issue_code transfer)"
# Advance only the synthetic subscription past its deadline in the isolated database.
# Use the same explicit expiry boundary as Delivery service_backups.py.
expired="$(docker compose --env-file "$state/compose.env" -f delivery-staging/delivery/deploy/compose.yaml exec -T -u postgres db psql -X -qAt -U postgres -d delivery -v ON_ERROR_STOP=1 -v "sid=$sid" <<'SQL'
WITH changed AS (
  UPDATE delivery.subscription SET valid_until=clock_timestamp()-interval '1 second'
  WHERE id=:'sid'::uuid RETURNING id
) SELECT count(*) FROM changed;
SQL
)"
test "$expired" = 1
transfer_phase expiredNewInstallation
echo RASCHET_TRANSFER_RESTORE_EXPIRY_PASS

# CE-03: a fresh trial and an actual emulator reboot. Never use a physical device.
sid="$(python3 -c 'from uuid import uuid4; print(uuid4())')"
auto_code="$(issue_code trial)"
echo "::add-mask::$auto_code"
adb shell am instrument -w -e class 'dev.ventry.raschet.AutoBackupStagingTest#prepareBeforeReboot' \
  -e activation "$auto_code" dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/auto-before-reboot.txt"
grep -Eq 'OK \(1 test\)' "$RUNNER_TEMP/auto-before-reboot.txt"
boot_before="$(adb shell settings get global boot_count | tr -d '\r')"
[[ "$boot_before" =~ ^[0-9]+$ ]]
adb reboot
timeout 180 adb wait-for-device
boot_ready=false
for attempt in $(seq 1 90); do
  if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]] &&
     adb shell pm path dev.ventry.raschet.licensedstaging >/dev/null 2>&1; then
    boot_ready=true; break
  fi
  sleep 2
done
[[ "$boot_ready" = true ]]
boot_after="$(adb shell settings get global boot_count | tr -d '\r')"
[[ "$boot_after" =~ ^[0-9]+$ && "$boot_after" -gt "$boot_before" ]]
adb reverse tcp:18444 tcp:18444
adb shell am instrument -w -e class 'dev.ventry.raschet.AutoBackupStagingTest#recoverAfterReboot' \
  dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/auto-after-reboot.txt"
grep -Eq 'OK \(1 test\)' "$RUNNER_TEMP/auto-after-reboot.txt"
echo RASCHET_AUTO_BACKUP_REBOOT_AND_RECOVERY_PASS

# Exercise restoration using a real Android Bundle on the same emulator.
adb shell am instrument -w -e class dev.ventry.raschet.presentation.BookFiltersRestoreTest \
  dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/raschet-filter-restore-test.txt"
grep -Eq 'OK \(2 tests\)' "$RUNNER_TEMP/raschet-filter-restore-test.txt"
echo RASCHET_FILTER_RESTORE_PASS

# Exercise v1/v2/v3/v4 migrations, workspace restore, real rollback and catalog constraints on isolated SQLite files.
adb shell am instrument -w -e class dev.ventry.raschet.LedgerSchemaMigrationTest \
  dev.ventry.raschet.licensedstaging.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/raschet-schema-test.txt"
grep -Eq 'OK \(4 tests\)' "$RUNNER_TEMP/raschet-schema-test.txt"
echo RASCHET_SCHEMA_MIGRATION_PASS
