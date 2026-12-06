#!/usr/bin/env bash
set -euo pipefail

# Install verified FoundationDB binaries into foundationdb/bin without system packages.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/release-assets.sh"
source "$SCRIPT_DIR/test-fdb-state.sh"

LIB_DIR="$BIN_DIR/lib"
VERSION_FILE="$BIN_DIR/.fdb-version"
CLIENT_DIGEST_FILE="$BIN_DIR/.fdb-client-sha256"
FDB_VERSION="${FDB_VERSION:-$(cat "$SCRIPT_DIR/../version.txt")}"

if [[ "${1:-}" == --version && -n "${2:-}" && $# == 2 ]]; then
  FDB_VERSION="$2"
elif (( $# != 0 )); then
  echo 'Usage: install-foundationdb.sh [--version VERSION]' >&2
  exit 1
fi

fail() { echo "[install-foundationdb] $*" >&2; exit 1; }
log() { echo "[install-foundationdb] $*"; }

if [[ -f "$PID_FILE" ]]; then
  running_pid="$(cat "$PID_FILE")"
  if is_running_pid "$running_pid"; then
    require_test_server_version "$running_pid" "$FDB_VERSION"
  fi
fi

os="$(uname -s)"
arch="$(uname -m)"
case "$os/$arch" in
  Darwin/arm64|Darwin/aarch64) package_arch=arm64; client=libfdb_c.dylib; library_arch=arm64 ;;
  Darwin/x86_64|Darwin/amd64) package_arch=x86_64; client=libfdb_c.dylib; library_arch=x86_64 ;;
  Linux/arm64|Linux/aarch64) package_arch=aarch64; client=libfdb_c.so; library_arch='ARM aarch64' ;;
  Linux/x86_64|Linux/amd64) package_arch=amd64; client=libfdb_c.so; library_arch=x86-64 ;;
  *) fail "Unsupported platform: $os/$arch" ;;
esac

binary_matches_version() {
  local binary="$1" version_output
  [[ -x "$binary" ]] || return 1
  version_output="$("$binary" --version)" || return 1
  [[ "$version_output" == *"(v$FDB_VERSION)"* ]]
}

library_matches_arch() {
  local library="$1" description
  [[ -s "$library" ]] || return 1
  description="$(LC_ALL=C file -Lb "$library")" || return 1
  [[ "$description" == *"$library_arch"* ]]
}

if [[ -f "$VERSION_FILE" && "$(cat "$VERSION_FILE")" == "$FDB_VERSION" ]] &&
   [[ -s "$CLIENT_DIGEST_FILE" ]] &&
   library_matches_arch "$LIB_DIR/$client" &&
   [[ "$(sha256_digest "$LIB_DIR/$client")" == "$(cat "$CLIENT_DIGEST_FILE")" ]] &&
   binary_matches_version "$BIN_DIR/fdbserver" 2>/dev/null && binary_matches_version "$BIN_DIR/fdbcli" 2>/dev/null; then
  log "FoundationDB $FDB_VERSION is already installed in $BIN_DIR"
  exit 0
fi

mkdir -p "$BIN_DIR"
tmp="$(mktemp -d "$BIN_DIR/.fdb-install.XXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/staged"

if [[ "$os" == Darwin ]]; then
  package="FoundationDB-${FDB_VERSION}_${package_arch}.pkg"
  log "Downloading $package"
  download_release_asset "$FDB_VERSION" "$package" "$tmp/$package"
  pkgutil --expand-full "$tmp/$package" "$tmp/payload"
else
  for component in clients server; do
    package="foundationdb-${component}_${FDB_VERSION}-1_${package_arch}.deb"
    log "Downloading $package"
    download_release_asset "$FDB_VERSION" "$package" "$tmp/$package"
    extract_deb_payload "$tmp/$package" "$tmp/payload" "$tmp/data.tar"
  done
fi

for name in fdbserver fdbcli "$client"; do
  artifact="$(find "$tmp/payload" -type f -name "$name" -print -quit)"
  [[ -n "$artifact" ]] || fail "Missing $name in FoundationDB $FDB_VERSION package"
  cp -p "$artifact" "$tmp/staged/$name"
done
binary_matches_version "$tmp/staged/fdbserver" || fail "Could not run fdbserver $FDB_VERSION from the package"
binary_matches_version "$tmp/staged/fdbcli" || fail "Could not run fdbcli $FDB_VERSION from the package"
library_matches_arch "$tmp/staged/$client" || fail "$client does not match $os/$arch"
sha256_digest "$tmp/staged/$client" > "$tmp/staged/.fdb-client-sha256"
printf '%s\n' "$FDB_VERSION" > "$tmp/staged/.fdb-version"

mkdir -p "$LIB_DIR"
rm -f "$VERSION_FILE"
mv -f "$tmp/staged/$client" "$LIB_DIR/$client"
mv -f "$tmp/staged/fdbserver" "$tmp/staged/fdbcli" "$BIN_DIR/"
mv -f "$tmp/staged/.fdb-client-sha256" "$CLIENT_DIGEST_FILE"
mv -f "$tmp/staged/.fdb-version" "$VERSION_FILE"
log "Installed FoundationDB $FDB_VERSION in $BIN_DIR"
if [[ "${VERBOSE:-0}" == 1 ]]; then
  ls -l "$BIN_DIR" "$LIB_DIR"
fi
