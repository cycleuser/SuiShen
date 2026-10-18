#!/usr/bin/env bash
# Install the APK on the connected phone and restore what a reinstall clears.
#
# Android disables an accessibility service when its package is replaced and
# drops the notification listener with it. Forgetting this is the number one
# cause of "all the tools stopped working after I rebuilt".
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${root}"
source scripts/enable_services.sh

apk="${1:-}"
if [[ -z "${apk}" ]]; then
  # A release APK is unsigned until you wire up your own key (see README), so the
  # default install target is the debug build.
  apk="$(find app/build/outputs/apk/debug -name '*.apk' -print 2>/dev/null | sort | tail -1)"
  if [[ -z "${apk}" ]]; then
    apk="$(find app/build/outputs/apk -name '*.apk' -print | sort | tail -1)"
  fi
fi
if [[ ! -f "${apk}" ]]; then
  echo "no APK found, run scripts/build.sh first" >&2
  exit 1
fi

echo "==> installing ${apk}"
"${adb}" install -r "${apk}"

echo "==> restoring accessibility + notification listener"
enable_accessibility
grant_runtime_permissions

echo
echo "Check with:  adb shell dumpsys accessibility | grep -c ${pkg}"
echo "Screen control needs the screen unlocked; the floating bubble needs"
echo "  adb shell appops set ${pkg} SYSTEM_ALERT_WINDOW allow"
