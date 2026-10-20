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

# Default to the release APK, because that is what build.sh produces. The old
# default was the debug APK, and the two together meant `build && install` could
# quietly install yesterday's debug build while the release one sat unused - which
# is exactly how a "fixed" bug stays visible on the phone.
variant="${1:-release}"
apk=""
if [[ -f "${variant}" ]]; then
  apk="${variant}"
  variant="explicit"
elif [[ "${variant}" == "debug" || "${variant}" == "release" ]]; then
  apk="$(find "app/build/outputs/apk/${variant}" -name '*.apk' -newer app/build.gradle.kts -print 2>/dev/null | sort | tail -1)"
  [[ -n "${apk}" ]] || apk="$(find "app/build/outputs/apk/${variant}" -name '*.apk' -print 2>/dev/null | sort | tail -1)"
fi
if [[ -z "${apk}" ]]; then
  apk="$(find app/build/outputs/apk -name '*.apk' -print 2>/dev/null | sort | tail -1)"
fi
if [[ -n "${apk}" && "${variant}" != "explicit" ]]; then
  echo "==> ${variant} APK: $(basename "$(dirname "$(dirname "${apk}")")")/$(basename "${apk}"), $(date -r "${apk}" '+%H:%M:%S')"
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

echo "==> waking and unlocking the phone"
"${root}/scripts/unlock.sh" || true

echo
echo "Check with:  adb shell dumpsys accessibility | grep -c ${pkg}"
echo "Screen control needs the screen unlocked; the floating bubble needs"
echo "  adb shell appops set ${pkg} SYSTEM_ALERT_WINDOW allow"
