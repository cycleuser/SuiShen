#!/usr/bin/env bash
# Wakes the phone and gets past the PIN lock so a scripted run is never waiting
# on a person: `make smoke` that stops at a keyguard is not a test.
#
#   scripts/unlock.sh          wake + unlock + keep the screen lit while on power
#   scripts/unlock.sh --lock   put the lock back (screen off, no stay-awake)
#
# The PIN is NOT in this file. It lives in local.properties (gitignored, already
# the place this repo keeps machine secrets) as:
#
#   device.pin=000000
#
# With no device.pin set the script only wakes and dismisses, which is all a
# swipe-lock or an unlocked phone needs.
#
# Stay-awake while charging is on purpose. A self-test run takes ten minutes; a
# screen that times out mid-run re-locks the phone and the remaining stages fail
# for a reason that has nothing to do with the app.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
source "${root}/scripts/env.sh"

props="${root}/local.properties"
pin=""
if [[ -f "${props}" ]]; then
  pin="$(sed -n 's/^device\.pin=//p' "${props}" | tail -n1 | tr -d '[:space:]')"
fi

unlock() {
  "${adb}" shell svc power stayon true >/dev/null 2>&1 || true
  "${adb}" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  sleep 1
  "${adb}" shell wm dismiss-keyguard >/dev/null 2>&1 || true
  sleep 1

  local focus
  focus="$("${adb}" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus || true)"
  case "${focus}" in
    *Bouncer*|*Keyguard*)
      ;;
    *)
      # Already in, or a swipe-only lock that dismiss-keyguard cleared.
      return 0
      ;;
  esac

  if [[ -z "${pin}" ]]; then
    echo "unlock: the phone is locked and local.properties has no device.pin" >&2
    return 1
  fi
  # Digits only: `input text` mangles % and non-ASCII, which is why this script
  # will not type a passphrase, only a numeric PIN.
  #
  # The keypad is behind an upward swipe on a phone like this one: waking it and
  # even `wm dismiss-keyguard` leave the alternate bouncer showing, where typed
  # digits land nowhere and the script used to report a perfectly good PIN as
  # wrong. So: swipe up, type, and give it a second attempt - a lock that survives
  # the first pass is usually a slow keypad, not a wrong code. Two failures then
  # really do mean the pin in local.properties is not the one on the phone.
  local size width height attempt
  size="$("${adb}" shell wm size 2>/dev/null | tail -n1 | grep -oE '[0-9]+x[0-9]+' || true)"
  width="${size%x*}"; height="${size#*x}"
  [[ "${width}" =~ ^[0-9]+$ ]] || width=1080
  [[ "${height}" =~ ^[0-9]+$ ]] || height=2400

  for attempt in 1 2; do
    "${adb}" shell input swipe "$((width / 2))" "$((height * 9 / 10))" \
      "$((width / 2))" "$((height * 3 / 10))" 250 >/dev/null 2>&1 || true
    sleep 1
    "${adb}" shell input text "${pin}" >/dev/null 2>&1
    sleep 1
    "${adb}" shell input keyevent KEYCODE_ENTER >/dev/null 2>&1
    sleep 1

    focus="$("${adb}" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus || true)"
    case "${focus}" in
      *Bouncer*|*Keyguard*) ;;
      *) return 0 ;;
    esac
  done

  focus="$("${adb}" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus || true)"
  case "${focus}" in
    *Bouncer*|*Keyguard*)
      echo "unlock: still locked - check device.pin in ${props}" >&2
      return 1
      ;;
  esac
}

lock() {
  "${adb}" shell svc power stayon false >/dev/null 2>&1 || true
  "${adb}" shell input keyevent KEYCODE_SLEEP >/dev/null 2>&1 || true
  echo "asleep, stay-awake off"
}

case "${1:-}" in
  --lock) lock ;;
  *) unlock; echo "unlocked, screen held awake while on power" ;;
esac
