# Shared paths and process ownership checks for the local test database.
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
BIN_DIR="$ROOT_DIR/foundationdb/bin"
STATE_DIR="$ROOT_DIR/build/testdatastore"
CLUSTER_FILE="$STATE_DIR/fdb.cluster"
DATA_DIR="$STATE_DIR/data"
LOG_DIR="$STATE_DIR/logs"
PID_FILE="$STATE_DIR/fdbserver.pid"
SERVER_VERSION_FILE="$STATE_DIR/fdbserver.version"

is_running_pid() {
  [[ "$1" =~ ^[1-9][0-9]*$ ]] && kill -0 "$1" 2>/dev/null
}

is_test_server() {
  local command_line
  command_line="$(ps -ww -p "$1" -o command=)" || return 1
  [[ "$command_line" == "$BIN_DIR/fdbserver --cluster-file $CLUSTER_FILE "* &&
     "$command_line" == *" --datadir $DATA_DIR "* ]]
}

require_test_server_version() {
  local pid="$1" requested_version="$2" started_version
  if ! is_test_server "$pid"; then
    echo "PID $pid does not identify this checkout's FoundationDB test server." >&2
    return 1
  fi
  if [[ ! -s "$SERVER_VERSION_FILE" ]]; then
    echo "The running test server's version is unknown. Stop it before using FoundationDB $requested_version." >&2
    return 1
  fi
  started_version="$(cat "$SERVER_VERSION_FILE")"
  if [[ "$started_version" != "$requested_version" ]]; then
    echo "The test server is running FoundationDB $started_version. Stop it before using FoundationDB $requested_version." >&2
    return 1
  fi
}
