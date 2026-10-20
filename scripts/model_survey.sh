#!/usr/bin/env bash
# Survey every model that is physically on the phone, and print the report.
#
# The self-test measures the one model that happens to be selected. This one loads
# every GGUF in files/models in turn (and the two sense models through their own
# slot), records load time, context, decode speed and one answer in each language,
# then unloads before the next file - so the phone never has to hold two of them.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${root}"
source scripts/enable_services.sh

report="model-survey.txt"
timeout="${TIMEOUT:-900}"
external="/sdcard/Android/data/${pkg}/files/${report}"

# A stale report is how a broken run looks like a passing one.
"${adb}" shell "rm -f ${external}" 2>/dev/null || true
"${adb}" shell "run-as ${pkg} rm -f files/${report}" 2>/dev/null || true
rm -f "/tmp/${report}" 2>/dev/null || true

if ! wait_for_binding 2>/dev/null; then
  echo "==> binding the accessibility service"
  enable_accessibility || true
fi

# A fifteen-minute survey that re-locks halfway through is a survey with holes in it.
echo "==> waking and unlocking the phone"
"${root}/scripts/unlock.sh" || true

echo "==> surveying the models on ${pkg}"
"${adb}" logcat -c 2>/dev/null || true
"${adb}" shell am start -n "${pkg}/.ui.MainActivity" --ez survey true >/dev/null

for ((waited = 0; waited < timeout; waited += 10)); do
  sleep 10
  "${adb}" exec-out "cat ${external}" >/tmp/"${report}" 2>/dev/null || true
  if [[ -s /tmp/"${report}" ]] && grep -q "^==> " /tmp/"${report}"; then
    cat /tmp/"${report}"
    pass=$(grep -c '^\[PASS\]' /tmp/"${report}" || true)
    fail=$(grep -c '^\[FAIL\]' /tmp/"${report}" || true)
    warn=$(grep -c '^\[WARN\]' /tmp/"${report}" || true)
    printf '\n==> %s passed, %s warned, %s failed\n' "${pass:-0}" "${warn:-0}" "${fail:-0}"
    if [[ "${fail:-0}" -gt 0 ]]; then
      echo "==> FAILED" >&2
      exit 1
    fi
    exit 0
  fi
  printf '  ... %ds\n' "$((waited + 10))"
done

echo "no finished survey after ${timeout}s; log tail:" >&2
"${adb}" logcat -d -s SuiShen:I SuiShen:E SuiShenNative:I SuiShenNative:E 2>/dev/null | tail -40
exit 1
