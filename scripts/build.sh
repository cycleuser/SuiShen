#!/usr/bin/env bash
# Build the APK. Same environment the project was developed with; the proxy
# variables are cleared because empty *_proxy values break Gradle's JVM
# downloads on this machine (an empty http_proxy is not the same as none).
#
#   scripts/build.sh            # release APK
#   scripts/build.sh debug      # debug APK (installable next to release? no - same id)
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${root}"

: "${JAVA_HOME:=/Users/fred/jdk/zulu-17.jdk/Contents/Home}"
: "${ANDROID_HOME:=${HOME}/Library/Android/sdk}"
export JAVA_HOME ANDROID_HOME
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy

task=":app:assembleRelease"
[[ "${1:-}" == "debug" ]] && task=":app:assembleDebug"

if [[ ! -f app/src/main/cpp/llama.cpp/CMakeLists.txt ]]; then
  echo "llama.cpp missing, fetching it first"
  scripts/setup_llama.sh
fi

# Prefer the project wrapper; fall back to a system gradle (8.14+ required).
# GRADLE_BIN skips the wrapper entirely, which is handy when the wrapper has to
# download its own distribution.
if [[ -n "${GRADLE_BIN:-}" ]]; then
  gradle=("${GRADLE_BIN}")
elif [[ -x ./gradlew ]]; then
  gradle=(./gradlew)
else
  gradle=(gradle --no-daemon)
fi

echo "==> ${gradle[*]} ${task}"
"${gradle[@]}" "${task}"

echo
find app/build/outputs/apk -name '*.apk' -exec ls -lh {} \;
