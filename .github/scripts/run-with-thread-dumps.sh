#!/usr/bin/env bash
# Usage: run-with-thread-dumps.sh <log-file> <silence-seconds> <command...>
# Runs the command, also writing its output to <log-file>. Whenever the output is silent for more than
# <silence-seconds>, appends the process tree and thread dumps of all JVMs to thread-dumps.log (uploaded as a CI
# artifact), so that silent hangs can be diagnosed. Exits with the command's exit code.
set -uo pipefail

log_file=$1
silence_seconds=$2
shift 2

watchdog() {
  while true; do
    sleep 30
    if [ $(( $(date +%s) - $(stat -c %Y "$log_file") )) -gt "$silence_seconds" ]; then
      {
        echo "=== $(date -u '+%Y-%m-%d %H:%M:%S') $log_file silent for >${silence_seconds}s, dumping threads ==="
        ps -ef --forest
        for pid in $(jps -q); do
          echo "--- jcmd $pid Thread.print ---"
          jcmd "$pid" Thread.print || true
        done
      } >> thread-dumps.log 2>&1
    fi
  done
}

touch "$log_file"
watchdog &
watchdog_pid=$!
"$@" 2>&1 | tee "$log_file"
exit_code=${PIPESTATUS[0]}
kill "$watchdog_pid" 2>/dev/null || true
exit "$exit_code"
