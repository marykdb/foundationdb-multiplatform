# Shared download and extraction routines for official FoundationDB release packages.
sha256_digest() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

download_release_asset() {
  local version="$1" asset="$2" target="$3"
  local url="https://github.com/apple/foundationdb/releases/download/$version/$asset"
  local expected actual
  curl -fsSL --retry 5 --retry-delay 2 --connect-timeout 15 --max-time 240 "$url" -o "$target"
  curl -fsSL --retry 5 --retry-delay 2 --connect-timeout 15 --max-time 30 "$url.sha256" -o "$target.sha256"
  expected="$(awk 'NR == 1 { print tolower($1) }' "$target.sha256")"
  if [[ ! "$expected" =~ ^[a-f0-9]{64}$ ]]; then
    echo "Could not read SHA-256 checksum for $asset" >&2
    return 1
  fi
  actual="$(sha256_digest "$target")"
  if [[ "$actual" != "$expected" ]]; then
    echo "Checksum mismatch for $asset: expected $expected, got $actual" >&2
    return 1
  fi
}

extract_deb_payload() {
  local package="$1" destination="$2" archive="$3"
  local member
  member="$(ar -t "$package" | tr -d '\r' | sed -n '/^data\.tar\(\.[[:alnum:]]*\)\{0,1\}$/p')"
  if [[ -z "$member" || "$member" == *$'\n'* ]]; then
    echo "Expected one data archive in $package" >&2
    return 1
  fi
  mkdir -p "$destination"
  # GNU tar cannot auto-detect the compression format from stdin.
  ar -p "$package" "$member" > "$archive"
  tar -xf "$archive" -C "$destination"
}
