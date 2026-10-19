#!/usr/bin/env bash
# One place for the machine-specific bits. Source it, never run it:
#
#   source scripts/env.sh
#
# Everything can be overridden by exporting it first or by writing .env.local
# (gitignored), which is sourced at the end.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

: "${JAVA_HOME:=/Users/fred/jdk/zulu-17.jdk/Contents/Home}"
: "${ANDROID_HOME:=${HOME}/Library/Android/sdk}"
export JAVA_HOME ANDROID_HOME

# Empty *_proxy values break Gradle's own downloads; unset beats empty.
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy

pkg="com.cycleuser.suishen"

# Where the ZIM archives live on this machine; used by `make library`.
: "${ZIM_DIR:=${HOME}/Documents/重点文献}"

# Local overrides come before anything is derived from them.
if [[ -f "${root}/.env.local" ]]; then
  # shellcheck disable=SC1091
  source "${root}/.env.local"
fi

adb="${ANDROID_HOME}/platform-tools/adb"
[[ -x "${adb}" ]] || adb="$(command -v adb || true)"
[[ -n "${adb}" ]] || { echo "adb not found; set ANDROID_HOME" >&2; return 1 2>/dev/null || exit 1; }

gradle="${GRADLE_BIN:-}"
if [[ -z "${gradle}" ]]; then
  if [[ -x "${root}/gradlew" ]]; then gradle="${root}/gradlew"; else gradle="gradle --no-daemon"; fi
fi

export root pkg adb gradle ZIM_DIR
