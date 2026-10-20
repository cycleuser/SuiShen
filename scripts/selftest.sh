#!/usr/bin/env bash
# Run the self-test on the connected phone and print the report.
#
# The suite loads the model, benchmarks decode with and without the grammar,
# runs the tool catalogue and one full agent round trip, and writes everything
# - including failures - into the report file.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${root}"
source scripts/enable_services.sh

report="selftest-report.txt"
timeout="${TIMEOUT:-300}"
external="/sdcard/Android/data/${pkg}/files/${report}"

# Never trust a report that is already there: a stale one is how a broken run
# looks like a passing one.
"${adb}" shell "rm -f ${external}" 2>/dev/null || true
"${adb}" shell "run-as ${pkg} rm -f files/${report}" 2>/dev/null || true
rm -f "/tmp/${report}" 2>/dev/null || true

# The self-test is driven through an Activity extra because a background process
# cannot start a foreground service. singleTask + onNewIntent means the app may
# stay running, so the accessibility service survives - which the screen tools
# need. If it is not bound (after a reinstall or a force-stop) make it so.
if ! wait_for_binding 2>/dev/null; then
  echo "==> binding the accessibility service"
  enable_accessibility || true
fi

# Ten minutes of model loading inside a run that is allowed to time out and
# re-lock halfway through is a run nobody can read.
echo "==> waking and unlocking the phone"
"${root}/scripts/unlock.sh" || true

echo "==> starting the self-test"
"${adb}" logcat -c 2>/dev/null || true
"${adb}" shell am start -n "${pkg}/.ui.MainActivity" --ez selftest true >/dev/null

for ((waited = 0; waited < timeout; waited += 5)); do
  sleep 5
  for candidate in "${external}" ""; do
    if [[ -n "${candidate}" ]]; then
      "${adb}" exec-out "cat ${candidate}" >/tmp/"${report}" 2>/dev/null || true
    else
      "${adb}" exec-out "run-as ${pkg} cat files/${report}" >/tmp/"${report}" 2>/dev/null || true
    fi
    if [[ -s /tmp/"${report}" ]] && grep -q "^RESULT:" /tmp/"${report}"; then
      cat /tmp/"${report}"
      # A report is not a verdict: count the stages and let the exit code be the
      # thing a Makefile or a commit hook can act on.
      pass=$(grep -c '^\[PASS\]' /tmp/"${report}" || true)
      fail=$(grep -c '^\[FAIL\]' /tmp/"${report}" || true)
      warn=$(grep -c '^\[WARN\]' /tmp/"${report}" || true)
      skip=$(grep -c '^\[SKIP\]' /tmp/"${report}" || true)
      printf '\n==> %s passed, %s failed, %s warnings, %s skipped\n' \
        "${pass:-0}" "${fail:-0}" "${warn:-0}" "${skip:-0}"
      if [[ "${fail:-0}" -gt 0 ]]; then
        echo "==> FAILED" >&2
        exit 1
      fi
      exit 0
    fi
  done
  printf '  ... %ds\n' "$((waited + 5))"
done

echo "no finished report after ${timeout}s; log tail:" >&2
"${adb}" logcat -d -s SuiShen:I SuiShen:E SuiShenNative:I SuiShenNative:E 2>/dev/null | tail -40
exit 1
