#!/usr/bin/env bash
# Grant the permissions an adb-driven test run needs, and wait until the
# accessibility service is really bound.
#
# Two things learned the hard way:
#   * Reinstalling an app clears the accessibility setting, but Android does it
#     asynchronously - a single `settings put` right after `install -r` gets
#     wiped a second later. So: apply, wait, verify, retry.
#   * `am force-stop` unbinds the accessibility service and Android does not
#     bring it back until the setting is written again.
set -euo pipefail

: "${ANDROID_HOME:=${HOME}/Library/Android/sdk}"
adb="${ANDROID_HOME}/platform-tools/adb"
[[ -x "${adb}" ]] || adb="adb"

pkg="com.cycleuser.assistant"
svc="${pkg}/${pkg}.control.CycleUserAccessibilityService"
listener="${pkg}/${pkg}.control.CycleUserNotificationListener"

enable_accessibility() {
  for attempt in 1 2 3; do
    "${adb}" shell settings put secure enabled_accessibility_services "${svc}"
    "${adb}" shell settings put secure accessibility_enabled 1
    "${adb}" shell cmd notification allow_listener "${listener}"
    sleep 3
    have="$("${adb}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
    if [[ "${have}" == *"${pkg}"* ]]; then
      echo "    accessibility service registered (attempt ${attempt})"
      break
    fi
    echo "    attempt ${attempt}: Android cleared the setting again, retrying"
  done
  wait_for_binding
}

wait_for_binding() {
  for _ in $(seq 1 12); do
    if "${adb}" shell dumpsys accessibility | grep -q "Bound services:{Service\[label=CycleUser"; then
      echo "    accessibility service bound"
      return 0
    fi
    sleep 1
  done
  echo "    accessibility service is NOT bound; screen tools will report errors" >&2
  return 1
}

grant_runtime_permissions() {
  for p in CALL_PHONE SEND_SMS READ_CONTACTS RECORD_AUDIO ACCESS_COARSE_LOCATION \
           ACCESS_FINE_LOCATION POST_NOTIFICATIONS; do
    "${adb}" shell pm grant "${pkg}" "android.permission.${p}" 2>/dev/null || true
  done
}

# Allow being sourced for its functions, and do the whole thing when run.
if [[ "${BASH_SOURCE[0]}" == "${0}" ]]; then
  enable_accessibility
  grant_runtime_permissions
  echo "done. Overlay control additionally needs:"
  echo "  adb shell appops set ${pkg} SYSTEM_ALERT_WINDOW allow"
fi
