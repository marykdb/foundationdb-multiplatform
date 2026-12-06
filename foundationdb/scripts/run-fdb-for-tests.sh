#!/usr/bin/env bash
set -euo pipefail

# Start a local fdbserver for tests, ensuring it is installed.
# - Respects FDB_VERSION env var (optional)
# - Writes PID file to build/testdatastore/fdbserver.pid
# - Ensures cluster is configured (single memory) if uninitialized.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/test-fdb-state.sh"
LIB_DIR="$BIN_DIR/lib"

FDB_LISTEN="${FDB_LISTEN:-127.0.0.1:4500}"
FDB_VERSION_DEFAULT="7.3.81"
FDB_VERSION="${FDB_VERSION:-$FDB_VERSION_DEFAULT}"

mkdir -p "$DATA_DIR" "$LOG_DIR"

# Ensure local install exists and matches requested FoundationDB version.
bash "$SCRIPT_DIR/install-foundationdb.sh" --version "$FDB_VERSION"

export PATH="$BIN_DIR:$PATH"
# Set library paths for JVM tests to pick up libfdb_c; Gradle also sets java.library.path.
case "$(uname -s)" in
  Darwin) export DYLD_LIBRARY_PATH="$LIB_DIR:${DYLD_LIBRARY_PATH:-}" ;;
  Linux) export LD_LIBRARY_PATH="$LIB_DIR:${LD_LIBRARY_PATH:-}" ;;
esac

if [[ ! -x "$BIN_DIR/fdbcli" ]]; then
  echo "Missing FoundationDB CLI: $BIN_DIR/fdbcli" >&2
  exit 1
fi

if [[ -f "$CLUSTER_FILE" ]]; then
  if [[ "$(cat "$CLUSTER_FILE")" != test:*@"$FDB_LISTEN" ]]; then
    echo "Existing test state uses a different listener. Stop and clean it before changing FDB_LISTEN." >&2
    exit 1
  fi
else
  cluster_id="$(od -An -N16 -tx1 /dev/urandom | tr -d '[:space:]')"
  echo "test:$cluster_id@$FDB_LISTEN" > "$CLUSTER_FILE"
fi
export FDB_CLUSTER_FILE="$CLUSTER_FILE"

server_started=false
trap 'status=$?; if [[ "$status" != 0 && "$server_started" == true ]]; then FDB_CLEAN_MODE=none bash "$SCRIPT_DIR/stop-fdb-for-tests.sh" || true; fi' EXIT

start_server() {
  if [[ -f "$PID_FILE" ]]; then
    local pid
    pid="$(cat "$PID_FILE")"
    if is_running_pid "$pid"; then
      require_test_server_version "$pid" "$FDB_VERSION"
      return
    fi
  fi
  rm -f "$PID_FILE"

  set -x
  "$BIN_DIR/fdbserver" \
    --cluster-file "$CLUSTER_FILE" \
    --listen-address "$FDB_LISTEN" \
    --public-address "$FDB_LISTEN" \
    --datadir "$DATA_DIR" \
    --logdir "$LOG_DIR" \
    --locality-machineid maryk-tests \
    --locality-zoneid local-test \
    --knob_max_outstanding=400 \
    --knob_disable_posix_kernel_aio=1 \
    --knob_desired_teams_per_server=1 \
    --knob_min_available_space_ratio=0.001 \
    --memory 512MiB \
    --storage-memory 256MiB \
    --cache-memory 64MiB \
    >"$LOG_DIR/fdbserver.out" 2>&1 &
  set +x
  echo $! > "$PID_FILE"
  server_started=true
  printf '%s\n' "$FDB_VERSION" > "$SERVER_VERSION_FILE"
}

wait_ready() {
  # Wait until the cluster reports as available.
  for i in {1..60}; do
    is_running_pid "$PID" || return 1
    if "$BIN_DIR/fdbcli" --timeout 2 --exec "status minimal" 2>/dev/null | grep -qi "The database is available"; then
      return 0
    fi
    sleep 1
  done
  return 1
}

configure_if_needed() {
  # Configure a single-memory test database; ignore errors if it already exists.
  if [[ -x "$BIN_DIR/fdbcli" ]]; then
    local configure_output
    configure_output="$("$BIN_DIR/fdbcli" --timeout 15 --exec "configure new single memory tenant_mode=optional_experimental logs=1 commit_proxies=1 grv_proxies=1" 2>&1 || true)"
    if grep -qi "Database created" <<<"$configure_output"; then
      echo "$configure_output"
    elif grep -qi "Database already exists" <<<"$configure_output"; then
      echo "Reusing existing FoundationDB configuration"
    elif [[ -n "$configure_output" ]]; then
      echo "$configure_output" >&2
    fi
  fi
}

ensure_tenant_mode() {
  if [[ -x "$BIN_DIR/fdbcli" ]]; then
    local tenant_output
    tenant_output="$("$BIN_DIR/fdbcli" --timeout 15 --exec "configure tenant_mode=optional_experimental" 2>&1 || true)"
    if [[ -n "$tenant_output" ]]; then
      if grep -qi "error" <<<"$tenant_output" && ! grep -qi "already" <<<"$tenant_output"; then
        echo "$tenant_output" >&2
      else
        echo "$tenant_output"
      fi
    fi
  fi
}

verify_tenant_support() {
  local verify_output
  if ! verify_output="$("$BIN_DIR/fdbcli" --timeout 15 --exec "tenant list" 2>&1)" ||
     grep -qiE '^(error:|.*tenants have been disabled)' <<<"$verify_output"; then
    echo "Tenant list failed: $verify_output" >&2
    return 1
  fi
  echo "$verify_output"
}

start_server

PID="$(cat "$PID_FILE")"
if [[ "$server_started" == "true" ]]; then
  echo "fdbserver started with PID $PID"
else
  echo "Reusing existing fdbserver (PID $PID)"
fi

# Fail fast if server exited immediately
sleep 0.5
if ! is_running_pid "$PID"; then
  echo "fdbserver exited immediately; see $LOG_DIR/fdbserver.out" >&2
  exit 1
fi

# Ensure configuration happens before waiting for availability
configure_if_needed

if ! wait_ready; then
  echo "fdbserver did not become ready in time" >&2
  exit 1
fi

ensure_tenant_mode
verify_tenant_support

echo "FoundationDB is ready for tests (PID $(cat "$PID_FILE"))"
