#!/usr/bin/env bash
# Build the SQLite shelf from the ZIM archives and put it on the phone.
#
#   scripts/push_library.sh                  # rebuild from $ZIM_DIR, then push
#   scripts/push_library.sh --push-only      # push the last build
#
# The archive is 370 MB and the phone reads it read-only, so this is a push, not
# a sync: replacing it is safe (progress and notes live in notes.db).
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/env.sh"

out="${LIBRARY_DB:-${root}/build/library/library.db}"
push_only=false
[[ "${1:-}" == "--push-only" ]] && push_only=true

if [[ "${push_only}" == false ]]; then
  shopt -s nullglob
  zims=("${ZIM_DIR}"/*.zim)
  shopt -u nullglob
  if [[ ${#zims[@]} -eq 0 ]]; then
    echo "no .zim files in ${ZIM_DIR} (set ZIM_DIR or put them there)" >&2
    exit 1
  fi
  # What the shelf is meant to hold: the reading collections plus the exam papers
  # built by scripts/build_exams_zim.py. Big research archives (AAAI, 物理) stay out
  # on purpose - the phone carries the DB, and gigabytes do not fit a commute.
  keep=()
  for z in "${zims[@]}"; do
    case "$(basename "$z")" in
      公有领域*|诺贝尔*|相声*|*真题*) keep+=("$z") ;;
    esac
  done
  [[ ${#keep[@]} -gt 0 ]] || { echo "no matching ZIM (公有领域*/诺贝尔*/*真题*)" >&2; exit 1; }
  mkdir -p "$(dirname "${out}")"
  python3 "${root}/scripts/build_library.py" "${out}" "${keep[@]}"
fi

[[ -f "${out}" ]] || { echo "no ${out}; run without --push-only first" >&2; exit 1; }

echo "==> pushing $(du -h "${out}" | cut -f1) to ${pkg}"
"${adb}" push "${out}" /data/local/tmp/library.db >/dev/null
"${adb}" shell "run-as ${pkg} mkdir -p files/library"
"${adb}" shell "run-as ${pkg} cp /data/local/tmp/library.db files/library/library.db"
"${adb}" shell "run-as ${pkg} ls -l files/library/library.db"
