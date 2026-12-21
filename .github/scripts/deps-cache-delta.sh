#!/usr/bin/env bash
# Finds the files a job added to the dependencies cache directories ($DEPS_CACHE_PATHS), so that they can be added to
# the cache saved on master.
#   deps-cache-delta.sh snapshot           records the files currently in the cache directories
#   deps-cache-delta.sh collect <archive>  archives the files added since the snapshot; creates no archive if none
set -euo pipefail

snapshot="$RUNNER_TEMP/deps-cache-files.txt"

# paths relative to $HOME, sorted
list_files() {
  while IFS= read -r path; do
    [[ -z "$path" ]] && continue
    dir="${path/#\~/$HOME}"
    if [[ -d "$dir" ]]; then find "$dir" -type f; fi
  done <<< "$DEPS_CACHE_PATHS" |
    # these change on every run, and would cause saving the cache every time
    { grep -v -E '\.(lock|part)$|/\.sbt/boot/update\.log$|/\.sbt/[^/]+/(server|staging|preferences)/' || true; } |
    sed "s|^$HOME/||" |
    sort
}

case "$1" in
  snapshot)
    list_files > "$snapshot"
    ;;
  collect)
    archive="$2"
    if [[ ! -f "$snapshot" ]]; then
      echo "No snapshot, skipping"
      exit 0
    fi
    added="$RUNNER_TEMP/deps-cache-added.txt"
    list_files | comm -13 "$snapshot" - > "$added"
    if [[ -s "$added" ]]; then
      echo "$(wc -l < "$added") new files, e.g.:"
      head -n 50 "$added"
      tar -C "$HOME" -cf "$archive" -T "$added"
    else
      echo "No new files"
    fi
    ;;
  *)
    echo "Unknown command: $1" >&2
    exit 1
    ;;
esac
