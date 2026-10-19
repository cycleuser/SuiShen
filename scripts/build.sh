#!/usr/bin/env bash
# Build the APK. Same environment the project was developed with; the proxy
# variables are cleared because empty *_proxy values break Gradle's JVM
# downloads on this machine (an empty http_proxy is not the same as none).
#
#   scripts/build.sh            # release APK
#   scripts/build.sh debug      # debug APK (installable next to release? no - same id)
set -euo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/env.sh"
cd "${root}"

task=":app:assembleRelease"
[[ "${1:-}" == "debug" ]] && task=":app:assembleDebug"

if [[ ! -f app/src/main/cpp/llama.cpp/CMakeLists.txt ]]; then
  echo "llama.cpp missing, fetching it first"
  scripts/setup_llama.sh
fi

echo "==> ${gradle} ${task}"
# shellcheck disable=SC2086
${gradle} ${task}

echo
find app/build/outputs/apk -name '*.apk' -exec ls -lh {} \;
