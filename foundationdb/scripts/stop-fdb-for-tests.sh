#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/test-fdb-state.sh"

# Control cleanup behavior after stopping the server:
#   FDB_CLEAN_MODE=data  (default) removes only the data directory
#   FDB_CLEAN_MODE=all   removes data and logs
#   FDB_CLEAN_MODE=none  keeps both
FDB_CLEAN_MODE="${FDB_CLEAN_MODE:-data}"

if [[ -f "$PID_FILE" ]]; then
  PID="$(cat "$PID_FILE")"
  if is_running_pid "$PID"; then
    if ! is_test_server "$PID"; then
      echo "PID $PID does not identify this checkout's FoundationDB test server." >&2
      exit 1
    fi
    kill "$PID" || true
    # Give it a moment to shut down
    for i in {1..20}; do
      if is_test_server "$PID"; then
        sleep 0.2
      else
        break
      fi
    done
    if is_test_server "$PID"; then
      echo "FoundationDB test server did not stop (PID $PID)." >&2
      exit 1
    fi
  fi
  rm -f "$PID_FILE"
  echo "Stopped fdbserver (PID $PID)"
else
  echo "No PID file; fdbserver not running?"
fi
rm -f "$SERVER_VERSION_FILE"

# Cleanup data/logs to remove the whole database content
case "$FDB_CLEAN_MODE" in
  data|all)
    if [[ -d "$DATA_DIR" ]]; then
      rm -rf "$DATA_DIR"
      echo "Removed data directory: $DATA_DIR"
    fi
    rm -f "$CLUSTER_FILE"
    if [[ "$FDB_CLEAN_MODE" == all && -d "$LOG_DIR" ]]; then
      rm -rf "$LOG_DIR"
      echo "Removed log directory: $LOG_DIR"
    fi
    ;;
  none)
    ;;
  *)
    echo "Unknown FDB_CLEAN_MODE='$FDB_CLEAN_MODE' (use data|all|none). Keeping files."
    ;;
esac
