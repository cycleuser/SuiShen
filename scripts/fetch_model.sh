#!/usr/bin/env bash
# Download a GGUF into app/src/main/assets/models/ so it gets bundled into the
# APK. The default is the model the app ships with; pass a Hugging Face,
# hf-mirror or ModelScope reference to bundle something else.
#
#   scripts/fetch_model.sh
#   scripts/fetch_model.sh Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf
#   scripts/fetch_model.sh https://modelscope.cn/models/Qwen/Qwen3-1.7B-GGUF/resolve/master/Qwen3-1.7B-Q8_0.gguf
#
# Nothing here is committed: assets/models/*.gguf is in .gitignore on purpose,
# so a clone stays small and nobody distributes weights they did not check.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
dest_dir="${root}/app/src/main/assets/models"
mkdir -p "${dest_dir}"

# owner/repo/file shorthand -> mirror URLs, same order the app tries them in.
ref="${1:-LiquidAI/LFM2.5-350M-GGUF/LFM2.5-350M-Q4_K_M.gguf}"
hf_mirrors=(https://hf-mirror.com https://huggingface.co)

urls=()
name=""
if [[ "${ref}" == http* ]]; then
  urls+=("${ref}")
  name="$(basename "${ref%%\?*}")"
else
  name="${ref##*/}"
  for m in "${hf_mirrors[@]}"; do
    urls+=("${m}/${ref%/}/resolve/main/${name}")
  done
  # ModelScope uses a different path shape; only worth a try for repo/file refs.
  if [[ "${ref}" == */*/* ]]; then
    owner_repo="$(dirname "${ref}")"
    urls+=("https://modelscope.cn/api/v1/models/${owner_repo}/repo?Revision=master&FilePath=${name}")
  fi
fi

target="${dest_dir}/${name}"
if [[ -s "${target}" ]]; then
  echo "already there: ${target} ($(du -h "${target}" | cut -f1))"
  echo "pass --force as the last argument to re-download"
  [[ "${2:-}" == "--force" ]] || exit 0
fi

tmp="${target}.part"
for url in "${urls[@]}"; do
  echo "==> ${url}"
  # -C - resumes a half-finished download, which matters at 200 MB+.
  if curl -fL --retry 3 --connect-timeout 15 -C - -o "${tmp}" "${url}"; then
    mv "${tmp}" "${target}"
    echo "saved ${target}"
    echo "  $(du -h "${target}" | cut -f1), sha256:"
    shasum -a 256 "${target}" | cut -c1-32 | sed 's/^/  /'
    echo
    echo "Rebuild now: scripts/build.sh"
    exit 0
  fi
  echo "    failed"
  rm -f "${tmp}"
done

echo "no mirror could deliver ${name}" >&2
exit 1
