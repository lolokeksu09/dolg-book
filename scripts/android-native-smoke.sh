#!/usr/bin/env bash
set -euo pipefail
mkdir -p android/build
phase="${RASCHET_CI_SMOKE_PHASE:-combined}"
case "$phase" in
  combined) ;;
  instrumentation|ui)
    if [[ "${GITHUB_ACTIONS:-}" != true || -n "${RASCHET_SIGNED_APK:-}" || ! "${RASCHET_CI_GRADLE_CACHE:-}" =~ ^[01]$ ]]; then
      echo 'Split smoke phases require isolated debug GitHub CI' >&2
      exit 1
    fi
    packages=$(adb shell pm list packages | tr -d '\r')
    if grep -Eq '^package:dev\.ventry\.raschet($|\.)' <<< "$packages"; then
      echo 'Split smoke requires a pristine emulator' >&2
      exit 1
    fi
    ;;
  *) echo 'Invalid CI smoke phase' >&2; exit 1 ;;
esac
if [[ "${RASCHET_UI_PROBE:-0}" == 1 && -n "${RASCHET_SIGNED_APK:-}" ]]; then
  echo 'UI API pilot is debug-only' >&2
  exit 1
fi
if [[ -n "${RASCHET_SIGNED_APK:-}" ]]; then
  APK="$RASCHET_SIGNED_APK"
  PACKAGE=dev.ventry.raschet
  test -s "$APK"
  adb install "$APK"
else
  APK=android/app/build/outputs/apk/debug/app-debug.apk
  PACKAGE=dev.ventry.raschet.nativev031
  if [[ "$phase" == ui ]]; then
    # The independent UI job builds the same debug variant before emulator startup.
    test -s "$APK"
    sha256sum "$APK"
    adb install "$APK"
    echo 'RASCHET_SPLIT_UI_FRESH_INSTALL'
  else
    # connectedDebugAndroidTest builds and installs both APKs; no redundant assemble/install.
    # Instrumentation tests run only with the isolated debug package.
    instrumentation_start=$(date +%s)
    if [[ -n "${RASCHET_CI_GRADLE_CACHE:-}" ]]; then
      case "$RASCHET_CI_GRADLE_CACHE" in
        1) cache_flag=--build-cache ;;
        0) cache_flag=--no-build-cache ;;
        *) echo 'Invalid debug CI Gradle cache mode' >&2; exit 1 ;;
      esac
      RASCHET_CI_REQUIRE_FRESH_TESTS=1 bash scripts/android-test-with-retry.sh -p android connectedDebugAndroidTest --no-daemon "$cache_flag" --console=plain
    else
      bash scripts/android-test-with-retry.sh -p android connectedDebugAndroidTest --no-daemon
    fi
    printf 'RASCHET_INSTRUMENTATION_SECONDS=%s\n' "$(($(date +%s)-instrumentation_start))"
    test -s "$APK"
    # Expose capacity benchmark measurements in CI before clearing logcat.
    adb logcat -d -s RaschetBenchmark:I '*:S' | tee android/build/raschet-benchmark.txt
    if [[ "$phase" == instrumentation ]]; then
      sha256sum "$APK"
      echo 'RASCHET_SPLIT_INSTRUMENTATION_PASS'
      exit 0
    fi
    adb install -r "$APK"
  fi
fi
adb logcat -c
# Preserve the failing UI and runtime evidence even when an early assertion fails.
trap 'rc=$?; if [[ "$rc" -ne 0 ]]; then echo "Smoke failed at line ${LINENO} (exit $rc)" >&2; adb exec-out screencap -p > android/build/native-failure.png || true; adb logcat -d -s AndroidRuntime:E ActivityManager:W > android/build/android-runtime-errors.txt || true; fi; if declare -F stop_ui_probe >/dev/null; then stop_ui_probe || { if [[ "$rc" -eq 0 ]]; then rc=1; fi; }; fi; exit "$rc"' EXIT
if [[ "${RASCHET_UI_PROBE:-0}" == 1 ]]; then
  source scripts/ci-ui-probe.sh
  start_ui_probe
fi
ui_start=$(date +%s)
ui_dump_count=0
ui_dump_ms=0
ui_stage_start=$(date +%s%3N)
ui_stage_dumps=0
ui_stage_dump_ms=0
ui_stage_done() {
  local now
  now=$(date +%s%3N)
  printf 'RASCHET_UI_STAGE=%s elapsed_ms=%s dumps=%s dump_ms=%s\n' "$1" "$((now-ui_stage_start))" "$((ui_dump_count-ui_stage_dumps))" "$((ui_dump_ms-ui_stage_dump_ms))"
  ui_stage_start=$now
  ui_stage_dumps=$ui_dump_count
  ui_stage_dump_ms=$ui_dump_ms
}
source scripts/ci-ui-input.sh
adb shell am start -W -n "$PACKAGE/dev.ventry.raschet.SplashActivity"

dump_ui() {
  local start
  start=$(date +%s%3N)
  # One remote command; remove the previous dump so stale UI can never pass an assertion.
  if [[ "${RASCHET_UI_PROBE:-0}" == 1 ]]; then
    if ! python3 scripts/ci-ui-probe-client.py dump > android/build/native-ui.xml; then
      printf 'UI dump failed: call-site line=%s completed_dumps=%s\n' "${BASH_LINENO[0]}" "$ui_dump_count" >&2
      return 1
    fi
  else
    adb shell -T 'rm -f /sdcard/raschet-ui.xml && uiautomator dump /sdcard/raschet-ui.xml >/dev/null && cat /sdcard/raschet-ui.xml' > android/build/native-ui.xml || return 1
  fi
  grep -Fq '</hierarchy>' android/build/native-ui.xml || return 1
  ui_dump_count=$((ui_dump_count+1))
  ui_dump_ms=$((ui_dump_ms+$(date +%s%3N)-start))
}
# Adaptive waits are debug API-only; CLI and signed smoke retain the original delay/dump.
source scripts/ci-ui-wait.sh
find_text() {
  local target="$1" match_mode="${2:-exact}" action="${3:-tap}" coords attempt
  # Off-screen practice actions require scrolling on compact displays.
  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    dump_ui
    if coords=$(python3 - "$target" "$match_mode" <<'PY'
import re, sys, xml.etree.ElementTree as ET
target, mode=sys.argv[1:3]
for node in ET.parse("android/build/native-ui.xml").iter("node"):
    description=node.attrib.get("content-desc","")
    if node.attrib.get("text")==target or description==target or (mode=="client" and description.startswith(target+", остаток ")):
        nums=[int(s) for s in re.findall(r"\d+",node.attrib.get("bounds",""))]
        if len(nums)==4 and nums[3] > nums[1]:
            print(f"{(nums[0]+nums[2])//2} {(nums[1]+nums[3])//2}")
            sys.exit(0)
sys.exit(1)
PY
    ); then
      if [[ "$action" == tap ]]; then adb shell input tap $coords; fi
      return 0
    fi
    if (( attempt <= 4 )); then
      adb shell input swipe 540 1490 540 730 300
    else
      adb shell input swipe 540 730 540 1490 300
    fi
    sleep 0.35
  done
  echo "Cannot find UI target after scrolling: $target" >&2
  return 1
}
tap_text() { find_text "$1" "${2:-exact}" tap; }
reveal_text() { find_text "$1" "${2:-exact}" reveal; }
# Wait for the actual onboarding screen; only recover the known unrelated launcher ANR.
ready=false
for attempt in 1 2 3 4 5 6; do
  sleep 1
  dump_ui
  if grep -Fq 'Знакомьтесь, Ventry' android/build/native-ui.xml; then ready=true; break; fi
  if grep -Fq "Pixel Launcher isn't responding" android/build/native-ui.xml; then
    echo "System Pixel Launcher ANR before onboarding; closing only that system dialog" >&2
    cp android/build/native-ui.xml android/build/native-launcher-anr.xml
    tap_text 'Close app'
    adb shell am start -W -n "$PACKAGE/dev.ventry.raschet.SplashActivity"
  fi
done
if [[ "$ready" != true ]]; then echo 'Expected fresh onboarding did not appear' >&2; exit 1; fi
grep -Fq 'Знакомьтесь, Ventry' android/build/native-ui.xml
grep -Fq 'ПЕРВЫЙ ПРОДУКТ VENTRY' android/build/native-ui.xml
grep -Fq 'Долговая книга для небольшого магазина' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-ventry.png
tap_text 'Посмотреть возможности'
wait_ui_text 0.35 'Скрыть возможности'
grep -Fq 'Скрыть возможности' android/build/native-ui.xml
grep -Fq 'Принимайте оплаты и проверяйте остаток' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-ventry-expanded.png
tap_text 'Как это работает'
wait_ui_text 0.5 'Записывайте долги быстро'
grep -Fq 'Записывайте долги быстро' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-1.png
tap_text 'Добавить пример клиента'
wait_ui_text 0.4 'Клиент добавлен · остаток 0 ₽'
grep -Fq 'Клиент добавлен · остаток 0 ₽' android/build/native-ui.xml
tap_text 'Записать долг · 1 200 ₽'
wait_ui_text 0.4 'Долг: 1 200 ₽'
grep -Fq 'Долг: 1 200 ₽' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-1-practice.png
tap_text 'Далее'
wait_ui_text 1 'Принимайте оплаты без путаницы'
grep -Fq 'Принимайте оплаты без путаницы' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-2.png
tap_text 'Внести 400 ₽'
sleep 0.4
dump_ui
grep -Fq '800 ₽' android/build/native-ui.xml
tap_text 'Погасить полностью'
wait_ui_text 0.4 'Долг погашен.'
grep -Fq 'Долг погашен.' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-2-practice.png
tap_text 'Далее'
wait_ui_text 1 'Ваша книга всегда под рукой'
grep -Fq 'Ваша книга всегда под рукой' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-3.png
tap_text 'Показать состав JSON'
sleep 0.4
dump_ui
grep -Fq 'Клиенты и контакты' android/build/native-ui.xml
if ! grep -Fq 'Здесь файл не создаётся' android/build/native-ui.xml; then
  adb shell input swipe 540 1490 540 730 300
  sleep 0.35
  dump_ui
fi
grep -Fq 'Здесь файл не создаётся' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-intro-3-practice.png
tap_text 'Начать работу'
sleep 2
dump_ui
grep -Fq 'Добавить первого клиента' android/build/native-ui.xml
if grep -Fq 'Фильтры клиентов' android/build/native-ui.xml; then
    echo 'Empty client list must not show filters'; exit 1
fi
adb exec-out screencap -p > android/build/native-clients.png
tap_text 'Книга'
sleep 1
dump_ui
grep -Fq 'Общая задолженность' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-home.png
# Capture the actual new card and verify its navigation on the empty book.
tap_text 'Статистика'
sleep 1
reveal_text 'Общая задолженность на сегодня'
adb exec-out screencap -p > android/build/native-analytics-empty.png
tap_text '← Книга'
sleep 0.5
reveal_text 'Долговая книга'
tap_text 'История'
sleep 0.5
dump_ui
grep -Fq 'История пока пустая' android/build/native-ui.xml
if grep -Fq 'Период истории' android/build/native-ui.xml; then
    echo 'Empty history must not show period filters'; exit 1
fi
adb exec-out screencap -p > android/build/native-history.png
tap_text 'Настройки'
sleep 0.5
dump_ui
grep -Fq 'Ежедневно проверять сроки' android/build/native-ui.xml
grep -Fq 'Резервные копии' android/build/native-ui.xml
if grep -Fq 'Создать защищённую точку' android/build/native-ui.xml; then
    echo 'Backup settings should be collapsed initially'; exit 1
fi
adb exec-out screencap -p > android/build/native-settings.png
find_visible() {
  local target="$1" attempt
  for attempt in 1 2 3 4 5 6; do
    dump_ui
    if grep -Fq "$target" android/build/native-ui.xml; then return 0; fi
    adb shell input swipe 540 1500 540 740 280
    sleep 0.35
  done
  echo "Missing visible text: $target" >&2
  return 1
}
tap_text 'Резервные копии'
sleep 0.4
find_visible 'JSON-копия ещё не сохранена'
find_visible 'Восстановить из JSON'
for i in 1 2 3 4 5; do adb shell input swipe 540 620 540 1570 230; done
tap_text 'Резервные копии'
sleep 0.3
tap_text 'Крупный текст'
sleep 0.5
adb exec-out screencap -p > android/build/native-settings-large.png
tap_text 'Крупный текст'
tap_text 'Клиенты'

ui_stage_done onboarding_empty_settings
# Full native UI transaction path, with fictitious records on the fresh CI emulator.
fill_form_input() {
  local index="$1" value="$2" coords
  dump_ui
  coords=$(python3 - "$index" <<'PY'
import re, sys, xml.etree.ElementTree as ET
index=int(sys.argv[1])
fields=[node for node in ET.parse("android/build/native-ui.xml").iter("node")
        if node.attrib.get("class")=="android.widget.EditText"]
if len(fields)<=index: sys.exit("Input missing at index "+str(index))
nums=[int(s) for s in re.findall(r"\d+",fields[index].attrib.get("bounds",""))]
if len(nums)!=4: sys.exit("No input coordinates")
print(f"{(nums[0]+nums[2])//2} {(nums[1]+nums[3])//2}")
PY
  )
  ui_input_actions fill "$coords" "$value"
}
replace_form_input() {
  local index="$1" value="$2" coords
  dump_ui
  coords=$(python3 - "$index" <<'PY'
import re, sys, xml.etree.ElementTree as ET
index=int(sys.argv[1])
fields=[node for node in ET.parse("android/build/native-ui.xml").iter("node")
        if node.attrib.get("class")=="android.widget.EditText"]
if len(fields)<=index: sys.exit("Input missing at index "+str(index))
nums=[int(s) for s in re.findall(r"\d+",fields[index].attrib.get("bounds",""))]
if len(nums)!=4: sys.exit("No input coordinates")
print(f"{(nums[0]+nums[2])//2} {(nums[1]+nums[3])//2}")
PY
  )
  ui_input_actions replace "$coords" "$value"
}

tap_text 'Добавить первого клиента'
sleep 0.4
fill_form_input 0 TestBuyer
tap_text 'Сохранить'
sleep 0.6
dump_ui
grep -Fq 'TestBuyer' android/build/native-ui.xml
tap_text 'TestBuyer' client
sleep 0.4
tap_text '+ Долг'
sleep 0.4
fill_form_input 0 1200
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq '200,00' android/build/native-ui.xml
tap_text 'Оплата'
sleep 0.4
fill_form_input 0 400
dump_ui
grep -Fq 'Остаток после записи: 800,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-payment-projection.png
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq '800,00' android/build/native-ui.xml
grep -Fq 'История клиента' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-client-compact.png
# Open each debt/payment record and verify its actual remaining/current balance.
tap_text 'Запись · 1 200,00 ₽'
wait_ui_text 0.3 'Осталось по записи: 800,00 ₽'
grep -Fq 'Осталось по записи: 800,00 ₽' android/build/native-ui.xml
grep -Fq 'Текущий долг клиента: 800,00 ₽' android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.3
# The latest payment can be corrected; its preview must match the transaction guard.
tap_text 'Запись · 400,00 ₽'
sleep 0.3
tap_text 'Исправить эту запись'
sleep 0.3
replace_form_input 0 300
wait_ui_text 0.3 'Остаток после исправления: 900,00 ₽'
grep -Fq 'Остаток после исправления: 900,00 ₽' android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.3
# Reopen the unchanged payment and inspect the reversal projection without saving it.
tap_text 'Запись · 400,00 ₽'
sleep 0.3
tap_text 'Отменить эту запись'
wait_ui_text 0.3 'Остаток после отмены: 1 200,00 ₽'
grep -Fq 'Остаток после отмены: 1 200,00 ₽' android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.3
tap_text 'Ещё действия'
sleep 0.3
tap_text 'Погасить весь остаток'
sleep 0.4
dump_ui
python3 - <<'PY'
import xml.etree.ElementTree as ET
fields=[n.attrib.get('text','') for n in ET.parse('android/build/native-ui.xml').iter('node')
        if n.attrib.get('class')=='android.widget.EditText']
assert '800,00' in fields, 'Full repayment form must be prefilled, not executed automatically'
PY
tap_text 'Закрыть'
sleep 0.4
tap_text 'Книга'
sleep 0.4
dump_ui
grep -Fq '800,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-ledger-800.png
tap_text 'Клиенты'
sleep 0.4
tap_text 'Фильтры клиентов'
sleep 0.3
dump_ui
grep -Fq 'Выбрано' android/build/native-ui.xml
tap_text 'С долгом'
sleep 0.4
dump_ui
grep -Fq 'TestBuyer' android/build/native-ui.xml
tap_text 'Фильтры клиентов'
sleep 0.3
dump_ui
python3 - <<'PY'
import xml.etree.ElementTree as ET
nodes=list(ET.parse("android/build/native-ui.xml").iter("node"))
assert any(n.get("content-desc")=="С долгом" and n.get("selected")=="true" for n in nodes), "Current debt filter must be selected"
PY
tap_text 'Просрочка'
sleep 0.4
dump_ui
grep -Fq 'Просроченных долгов нет' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-clients-filtered.png
tap_text 'Фильтры клиентов'
sleep 0.3
tap_text 'Все'
sleep 0.4
tap_text 'Настройки'
sleep 0.6
tap_text 'Резервные копии'
sleep 0.3
tap_text 'Создать защищённую точку'
sleep 0.6
tap_text 'Восстановить защищённую точку'
wait_ui_text 0.4 'Восстановить точку?'
grep -Fq 'Восстановить точку?' android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.2
tap_text 'Книга'

# On a clean CI emulator only: reinstall the same signed candidate without
# uninstall/clear. This tests persistence across reinstall, not a version upgrade.
if [[ -n "${RASCHET_SIGNED_APK:-}" ]]; then
  adb install -r "$APK"
fi
ui_stage_done transactions_and_reinstall
# Reopen: the onboarding must not be shown twice and the remaining debt persists.
adb shell am force-stop "$PACKAGE"
adb shell am start -W -n "$PACKAGE/dev.ventry.raschet.SplashActivity"
sleep 3
dump_ui
if grep -Fq 'Знакомьтесь, Ventry' android/build/native-ui.xml || grep -Fq 'Записывайте долги быстро' android/build/native-ui.xml; then
    echo 'Onboarding shown again after completion'
    exit 1
fi
grep -Fq 'Общая задолженность' android/build/native-ui.xml
grep -Fq '800,00' android/build/native-ui.xml
tap_text 'Финансовый отчёт'
wait_ui_text 0.5 'Остаток на конец'
grep -Fq 'Остаток на конец' android/build/native-ui.xml
grep -Fq '800,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-period-report.png
tap_text 'Период отчёта'
sleep 0.3
tap_text 'Сегодня'
sleep 0.4
dump_ui
grep -Fq '800,00' android/build/native-ui.xml
tap_text 'Операции периода'
sleep 0.4
tap_text 'Сбросить даты'
sleep 0.3
tap_text 'Клиенты'
sleep 0.4
tap_text 'Фильтры клиентов'
sleep 0.3
tap_text 'Рабочие'
sleep 0.3
tap_text '+ Добавить клиента'
sleep 0.4
fill_form_input 0 ArchiveBuyer
tap_text 'Сохранить'
sleep 0.5
tap_text 'ArchiveBuyer' client
sleep 0.4
tap_text 'Ещё действия'
sleep 0.3
tap_text 'В избранное'
sleep 0.4
tap_text 'Ещё действия'
sleep 0.3
tap_text 'В архив'
sleep 0.5
dump_ui
grep -Fq 'ArchiveBuyer' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-client-archive.png
tap_text 'ArchiveBuyer' client
sleep 0.4
tap_text 'Вернуть из архива'
sleep 0.4
tap_text 'Фильтры клиентов'
sleep 0.3
tap_text 'Избранные'
sleep 0.4
dump_ui
grep -Fq 'ArchiveBuyer' android/build/native-ui.xml
tap_text 'Фильтры клиентов'
sleep 0.3
tap_text 'Рабочие'
sleep 0.3
tap_text 'Книга'
sleep 0.4
dump_ui
grep -Fq '800,00' android/build/native-ui.xml

ui_stage_done persistence_archive
# The catalog belongs to settings, not home; manual itemized debt remains optional.
dump_ui
if grep -Fq 'Каталог товаров' android/build/native-ui.xml; then
  echo 'Unexpected catalog on home'; exit 1
fi
tap_text 'Клиенты'
sleep 0.4
tap_text 'TestBuyer' client
sleep 0.4
tap_text 'Ещё действия'
sleep 0.3
tap_text 'Долг по товарам'
sleep 0.4
dump_ui
if grep -Fq 'Выбрать из каталога' android/build/native-ui.xml; then
  echo 'Unexpected catalog picker in a clean empty catalog'; exit 1
fi
tap_text 'Название товара'
ui_input_actions text '' QA-Apple
sleep 0.3
tap_text '0,00'
ui_input_actions text '' 150
sleep 0.4
# Closing and reopening must retain the uncommitted purchase without changing the ledger.
tap_text 'Закрыть'
sleep 0.4
tap_text 'Ещё действия'
sleep 0.3
tap_text 'Долг по товарам'
wait_ui_text 0.4 'Черновик покупки восстановлен.'
grep -Fq 'Черновик покупки восстановлен.' android/build/native-ui.xml
grep -Fq 'QA-Apple' android/build/native-ui.xml
grep -Fq 'Итого к записи: 150,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-purchase-form.png
tap_text 'Сохранить'
sleep 0.6
dump_ui
grep -Fq '950,00' android/build/native-ui.xml
tap_text 'Состав покупки · 1 поз.'
sleep 0.4
dump_ui
grep -Fq 'QA-Apple' android/build/native-ui.xml
grep -Fq '150,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-purchase-details.png
tap_text 'Закрыть'
sleep 0.3
tap_text 'Книга'

ui_stage_done catalog_purchase
# Quick debt creates a new customer and transaction without a separate client form.
tap_text '+ Записать долг'
sleep 0.5
fill_form_input 0 QuickBuyer
fill_form_input 1 321
dump_ui
grep -Fq 'Сумма новой записи: 321,00' android/build/native-ui.xml
grep -Fq 'Добавить телефон' android/build/native-ui.xml
tap_text 'Добавить телефон'
wait_ui_text 0.3 'Телефон (необязательно)'
grep -Fq 'Телефон (необязательно)' android/build/native-ui.xml
tap_text 'Скрыть телефон'
sleep 0.2
tap_text 'Сохранить'
sleep 0.6
reveal_text 'QuickBuyer'
grep -Fq '321,00' android/build/native-ui.xml
day=$(adb shell date +%d.%m.%y | tr -d '\r')
tap_text "$day"
sleep 0.3
dump_ui
grep -Fq 'раскрыть' android/build/native-ui.xml
if grep -Fq 'QuickBuyer' android/build/native-ui.xml; then
  echo 'Collapsed date still exposes its entries'; exit 1
fi
tap_text "$day"
sleep 0.3
reveal_text 'QuickBuyer'
tap_text 'QuickBuyer' client
sleep 0.4
dump_ui
grep -Fq 'Остаток долга' android/build/native-ui.xml
grep -Fq '321,00' android/build/native-ui.xml
# System Back returns to the originating book instead of the client directory.
adb shell input keyevent 4
sleep 0.4
dump_ui
grep -Fq 'Долговая книга' android/build/native-ui.xml
reveal_text 'QuickBuyer'

# Client directory plus can create a customer and the first debt in the same form.
tap_text 'Клиенты'
sleep 0.4
tap_text '+ Добавить клиента'
sleep 0.4
dump_ui
grep -Fq 'Дата записи' android/build/native-ui.xml
fill_form_input 0 DirectoryBuyer
fill_form_input 1 222
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq 'DirectoryBuyer' android/build/native-ui.xml
grep -Fq '222,00' android/build/native-ui.xml
tap_text 'DirectoryBuyer' client
sleep 0.4
tap_text '+ Долг'
sleep 0.4
dump_ui
grep -Fq 'Дата записи' android/build/native-ui.xml
fill_form_input 0 100
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq '322,00' android/build/native-ui.xml
tap_text 'Книга'
sleep 0.4
reveal_text 'DirectoryBuyer'

# Filter by debtor; matching rows retain their full-book outstanding amount.
tap_text 'Фильтры книги'
sleep 0.4
fill_form_input 0 DirectoryBuyer
tap_text 'Сохранить'
sleep 0.5
reveal_text 'DirectoryBuyer'
grep -Fq '322,00' android/build/native-ui.xml
if grep -Fq 'QuickBuyer' android/build/native-ui.xml; then
  echo 'Book search leaked another client'; exit 1
fi
tap_text 'Фильтры книги'
sleep 0.4
tap_text 'Сбросить все условия'
tap_text 'Сохранить'
sleep 0.4
tap_text "$day"
sleep 0.4
tap_text '+ Долг за этот день'
sleep 0.4
dump_ui
grep -Fq "$day" android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.3

# Payments journal: full-balance shortcut prefills only, explicit save posts once.
tap_text 'Книга'
sleep 0.4
tap_text 'Оплаты по датам'
wait_ui_text 0.4 'Полученные оплаты'
grep -Fq 'Полученные оплаты' android/build/native-ui.xml
grep -Fq '400,00' android/build/native-ui.xml
tap_text 'Принять оплату'
sleep 0.4
tap_text 'Выбрать · DirectoryBuyer'
sleep 0.4
tap_text 'Весь остаток'
wait_ui_text 0.4 'Остаток после записи: 0,00'
grep -Fq 'Остаток после записи: 0,00' android/build/native-ui.xml
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq 'Полученные оплаты' android/build/native-ui.xml
reveal_text 'DirectoryBuyer'
grep -Fq '322,00' android/build/native-ui.xml
tap_text 'Долги по датам'
sleep 0.4

# Repeat the last amount for a fully paid client without creating a duplicate customer.
tap_text 'Новый долг · DirectoryBuyer'
sleep 0.4
tap_text 'Повторить сумму: 100,00 ₽'
wait_ui_text 0.3 'Остаток после записи: 100,00'
grep -Fq 'Остаток после записи: 100,00' android/build/native-ui.xml
tap_text 'Закрыть'
sleep 0.4
tap_text 'Новый долг · DirectoryBuyer'
sleep 0.4
tap_text 'Повторить сумму: 100,00 ₽'
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq 'Долговая книга' android/build/native-ui.xml
reveal_text 'DirectoryBuyer'
tap_text 'DirectoryBuyer' client
sleep 0.4
dump_ui
grep -Fq 'Остаток долга' android/build/native-ui.xml
grep -Fq '100,00' android/build/native-ui.xml
tap_text 'Книга'

# History search and inspection of the exact operation.
tap_text 'История'
sleep 0.4
tap_text 'Имя, телефон или комментарий'
ui_input_actions text '' DirectoryBuyer
sleep 0.4
dump_ui
grep -Fq 'DirectoryBuyer' android/build/native-ui.xml
if grep -Fq 'QuickBuyer' android/build/native-ui.xml; then
  echo 'History search leaked another client'; exit 1
fi
tap_text 'Запись · 100,00 ₽'
wait_ui_text 0.4 'Сведения об операции'
grep -Fq 'Сведения об операции' android/build/native-ui.xml
grep -Fq 'Исправить эту запись' android/build/native-ui.xml
tap_text 'Все операции клиента'
wait_ui_text 0.4 'Клиент: DirectoryBuyer'
grep -Fq 'Клиент: DirectoryBuyer' android/build/native-ui.xml
tap_text 'Книга'

ui_stage_done quick_debt_directory_payments_history
# Client-specific debt limit: denial first, explicit confirmation posts once.
tap_text 'Клиенты'
sleep 0.4
tap_text 'DirectoryBuyer' client
sleep 0.4
tap_text 'Ещё действия'
sleep 0.4
tap_text 'Лимит задолженности'
sleep 0.4
fill_form_input 0 150
tap_text 'Сохранить'
wait_ui_text 0.5 'Доступно 50,00'
grep -Fq 'Доступно 50,00' android/build/native-ui.xml
tap_text '+ Долг'
sleep 0.4
tap_text 'Повторить сумму: 100,00 ₽'
wait_ui_text 0.4 'После записи превышение 50,00'
grep -Fq 'После записи превышение 50,00' android/build/native-ui.xml
tap_text 'Сохранить'
wait_ui_text 0.4 'Превышен лимит задолженности'
grep -Fq 'Превышен лимит задолженности' android/build/native-ui.xml
tap_text 'Подтверждаю превышение лимита'
tap_text 'Сохранить'
wait_ui_text 0.5 'Превышение 50,00'
grep -Fq 'Превышение 50,00' android/build/native-ui.xml
tap_text 'Книга'

# Quick debt draft must survive closing without creating a client or operation.
tap_text '+ Записать долг'
sleep 0.4
fill_form_input 0 DraftBuyer
fill_form_input 1 123
tap_text 'Закрыть'
sleep 0.4
tap_text '+ Записать долг'
sleep 0.4
tap_text 'Продолжить черновик'
sleep 0.4
dump_ui
grep -Fq 'DraftBuyer' android/build/native-ui.xml
grep -Fq '123' android/build/native-ui.xml
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq 'DraftBuyer' android/build/native-ui.xml
tap_text '+ Записать долг'
sleep 0.4
dump_ui
if grep -Fq 'Продолжить черновик' android/build/native-ui.xml; then
  echo 'Committed draft still offered'; exit 1
fi
tap_text 'Закрыть'
sleep 0.3

ui_stage_done limits_and_draft
# Collections workspace: plan a real contact without changing the debt.
tap_text 'Возврат долгов'
wait_ui_text 0.4 'План работы с непогашенными долгами'
grep -Fq 'План работы с непогашенными долгами' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-collections.png
tap_text 'Имя или телефон'
ui_input_actions text '' DraftBuyer
sleep 0.4
dump_ui
grep -Fq 'DraftBuyer' android/build/native-ui.xml
tap_text 'Запланировать'
sleep 0.4
tap_text 'Сегодня'
tap_text 'Сохранить'
sleep 0.5
find_visible 'Связаться сегодня или раньше'
find_visible '123,00'
tap_text 'Требуют внимания'
sleep 0.4
find_visible 'DraftBuyer'
tap_text 'Изменить план'
sleep 0.4
tap_text 'Удалить план'
sleep 0.4
find_visible 'Нет должников по выбранным условиям.'
tap_text 'Книга'

# Promise for DraftBuyer: partial receipt, then complete promised amount.
tap_text 'Возврат долгов'
sleep 0.4
tap_text 'Имя или телефон'
ui_input_actions text '' DraftBuyer
sleep 0.4
tap_text 'Запланировать'
sleep 0.4
fill_form_input 0 100
tap_text 'Сохранить'
sleep 0.5
find_visible 'Обещано 100,00'
find_visible 'Осталось по обещанию: 100,00'
tap_text 'Принять оплату'
sleep 0.4
fill_form_input 0 40
tap_text 'Сохранить'
sleep 0.5
find_visible 'Осталось по обещанию: 60,00'
tap_text 'Принять оплату'
sleep 0.4
tap_text 'По обещанию: 60,00 ₽'
tap_text 'Сохранить'
sleep 0.5
find_visible 'Выполнено · получено 100,00'
tap_text 'Книга'

# A payment draft must not post on close, and reopening keeps the entered amount.
tap_text 'Клиенты'
sleep 0.4
tap_text 'Поиск по имени или телефону'
ui_input_actions text '' DraftBuyer
sleep 0.4
# Select the actual customer row, not the search EditText with identical text.
tap_text 'DraftBuyer, остаток 23,00 ₽'
sleep 0.4
dump_ui
grep -Fq 'История клиента' android/build/native-ui.xml
tap_text 'Оплата'
sleep 0.4
fill_form_input 0 10
tap_text 'Закрыть'
sleep 0.4
tap_text 'Оплата'
wait_ui_text 0.4 'Незавершённый черновик восстановлен'
grep -Fq 'Незавершённый черновик восстановлен' android/build/native-ui.xml
grep -Fq 'Остаток после записи: 13,00' android/build/native-ui.xml
tap_text 'Сохранить'
sleep 0.5
dump_ui
grep -Fq '13,00' android/build/native-ui.xml
tap_text 'Книга'

ui_stage_done collections_and_payment_draft
# Analytics: use real transactions from this smoke run, never sample dashboard data.
tap_text 'Статистика'
sleep 1
tap_text 'День'
sleep 1
reveal_text 'Общая задолженность на сегодня'
adb exec-out screencap -p > android/build/native-analytics-overview.png
tap_text 'Вкладка Клиенты'
sleep 0.5
reveal_text 'Рейтинг клиентов'
adb exec-out screencap -p > android/build/native-analytics-ranking.png
tap_text 'DraftBuyer'
sleep 0.8
reveal_text 'Остаток долга на сегодня'
grep -Fq '13,00' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-analytics-client.png
tap_text 'Вкладка Детали'
sleep 0.4
reveal_text 'Движение задолженности'
tap_text 'Вкладка Экспорт'
sleep 0.4
reveal_text 'Сохранить CSV'
tap_text 'Сохранить CSV'
wait_ui_text 0.4 'Экспорт данных клиента'
grep -Fq 'Экспорт данных клиента' android/build/native-ui.xml
tap_text 'Отмена'
tap_text '← Статистика'
sleep 0.7
reveal_text 'Рейтинг клиентов'
tap_text '← Книга'
sleep 0.4
reveal_text 'Долговая книга'
echo 'NATIVE_ANALYTICS_SMOKE_PASS'

adb logcat -d -s AndroidRuntime:E > android/build/android-runtime-errors.txt
if grep -F 'FATAL EXCEPTION' android/build/android-runtime-errors.txt; then
  echo 'Android crash observed during onboarding smoke test'
  exit 1
fi
ui_stage_done analytics
# Wide tablet: verify real dual-pane layout with existing QA book.
adb shell wm size 2000x1200
adb shell wm density 160
adb shell am force-stop "$PACKAGE"
adb shell am start -W -n "$PACKAGE/dev.ventry.raschet.SplashActivity"
sleep 3
tap_text 'Клиенты'
wait_ui_text 0.6 'Выберите клиента'
grep -Fq 'Выберите клиента' android/build/native-ui.xml
adb exec-out screencap -p > android/build/native-tablet-clients.png
adb shell wm size reset
adb shell wm density reset
ui_stage_done tablet
printf 'RASCHET_UI_SECONDS=%s UI_DUMP_COUNT=%s UI_DUMP_MS=%s\n' "$(($(date +%s)-ui_start))" "$ui_dump_count" "$ui_dump_ms"
printf 'RASCHET_UI_WAIT_COUNT=%s UI_WAIT_RETRIES=%s UI_WAIT_MS=%s\n' "$ui_wait_count" "$ui_wait_retries" "$ui_wait_ms"
if [[ "${RASCHET_UI_PROBE:-0}" == 1 ]]; then
  stop_ui_probe
  echo 'RASCHET_UI_API_SMOKE_PASS'
fi
echo 'NATIVE_ONBOARDING_SMOKE_PASS'
if [[ "$phase" == ui ]]; then echo 'RASCHET_SPLIT_UI_PASS'; fi
