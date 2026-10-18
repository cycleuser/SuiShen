#!/usr/bin/env bash
# Fetch llama.cpp into app/src/main/cpp/llama.cpp at the tag recorded in
# LLAMA_VERSION. The vendored tree is gitignored: a checkout of this repo is
# ~1 MB, and you add the engine with this script.
#
#   scripts/setup_llama.sh            # clone the pinned tag
#   scripts/setup_llama.sh b11800     # try a different tag
#   LLAMA_GIT=... scripts/setup_llama.sh
#
# Direct access to github.com is slow or blocked in some regions, so the script
# walks a list of mirrors and keeps the first clone that actually contains a
# CMakeLists.txt at the right commit.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
dest="${root}/app/src/main/cpp/llama.cpp"
version_file="${root}/LLAMA_VERSION"

tag="$(sed -n 's/^tag=//p' "${version_file}")"
want="$(sed -n 's/^commit=//p' "${version_file}")"
tag="${1:-${tag}}"

if [[ -f "${dest}/CMakeLists.txt" ]]; then
  have="$(git -C "${dest}" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "llama.cpp is already at ${dest}"
  echo "  HEAD ${have}"
  echo "  want ${want} (${tag})"
  if [[ "${have}" == "${want}"* || "${want}" == "" ]]; then
    echo "nothing to do"
    exit 0
  fi
  echo "refusing to overwrite an existing checkout; delete it first:"
  echo "  rm -rf ${dest}"
  exit 1
fi

remotes=(
  "https://github.com/ggml-org/llama.cpp"
  "https://gitclone.com/github.com/ggml-org/llama.cpp"
  "https://ghproxy.net/https://github.com/ggml-org/llama.cpp"
)
if [[ -n "${LLAMA_GIT:-}" ]]; then
  remotes=("${LLAMA_GIT}" "${remotes[@]}")
fi

mkdir -p "$(dirname "${dest}")"
for remote in "${remotes[@]}"; do
  echo "==> trying ${remote} @ ${tag}"
  # A single-branch, single-commit clone: the full history is ~700 MB and useless
  # for building an APK.
  if git clone --depth 1 --branch "${tag}" --single-branch "${remote}" "${dest}.tmp" >/dev/null 2>&1; then
    if [[ ! -f "${dest}.tmp/CMakeLists.txt" ]]; then
      echo "    cloned but no CMakeLists.txt, discarding"
      rm -rf "${dest}.tmp"
      continue
    fi
    head="$(git -C "${dest}.tmp" rev-parse HEAD)"
    echo "    cloned ${head}"
    if [[ -n "${want}" && "${head}" != "${want}"* ]]; then
      echo "    warning: HEAD ${head} does not match ${want} from LLAMA_VERSION."
      echo "    The mirror may not serve that tag. Expect build errors if the API moved."
    fi
    mv "${dest}.tmp" "${dest}"
    echo "llama.cpp ready at ${dest}"
    exit 0
  fi
  rm -rf "${dest}.tmp"
  echo "    failed"
done

echo "could not fetch llama.cpp from any of:" >&2
printf '  %s\n' "${remotes[@]}" >&2
echo "Clone it yourself into ${dest} at tag ${tag} and re-run." >&2
exit 1
