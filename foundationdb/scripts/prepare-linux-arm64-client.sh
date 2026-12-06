#!/usr/bin/env bash
# Extract an ARM64 client without executing it on the cross-compiler host.
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$script_dir/../.." && pwd)"
source "$script_dir/release-assets.sh"

version="${FDB_VERSION:-$(cat "$script_dir/../version.txt")}"
output="$root/build/linux-arm64-client/lib"
package="foundationdb-clients_${version}-1_aarch64.deb"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT

download_release_asset "$version" "$package" "$tmp/$package"
extract_deb_payload "$tmp/$package" "$tmp/payload" "$tmp/data.tar"
client="$(find "$tmp/payload" -type f -name libfdb_c.so -print -quit)"
test -n "$client"
file "$client" | grep -q 'ARM aarch64'
mkdir -p "$output"
mv -f "$client" "$output/libfdb_c.so"
