#!/usr/bin/env bash
set -euo pipefail

# Install or link FoundationDB locally for the current platform.
# - Installs/symlinks into: store/foundationdb/bin
# - Version selector via FDB_VERSION env var or --version flag. Only releases with
#   pinned checksums are accepted (default: 8.0.1).
# - Strategy:
#   * Always rebuild the CLI bundle from pinned release artifacts and verify
#     their checksums before extraction. Packages can be cached. Previously
#     installed binaries are not a replacement for verified release artifacts.
#       - macOS: download .pkg from GitHub Releases and extract.
#       - Linux: download .deb packages from GitHub Releases and extract.
#       - Windows: reject bundling until release artifacts and checksums are pinned.
# - FDB_INSTALL_RECOVERY_TOOLS=1 adds the backup and restore programs.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../../.." && pwd)"
BIN_DIR="$ROOT_DIR/store/foundationdb/bin"
LIB_DIR="$BIN_DIR/lib"
PACKAGE_CACHE_DIR="$BIN_DIR/packages"

FDB_VERSION_DEFAULT="8.0.1"
FDB_VERSION="${FDB_VERSION:-$FDB_VERSION_DEFAULT}"

if [[ "${1:-}" == "--version" && -n "${2:-}" ]]; then
  FDB_VERSION="$2"
fi

: "${VERBOSE:=0}"

mkdir -p "$BIN_DIR" "$LIB_DIR"

log() { echo "[install-foundationdb] $*"; }
warn() { echo "[install-foundationdb][WARN] $*" >&2; }
err() { echo "[install-foundationdb][ERROR] $*" >&2; exit 1; }

debug() {
  if [[ "${VERBOSE:-0}" == "1" ]]; then
    echo "[install-foundationdb][DEBUG] $*"
  fi
}
checksum_cmd() {
  if command -v sha256sum >/dev/null 2>&1; then
    echo "sha256sum"
  elif command -v shasum >/dev/null 2>&1; then
    echo "shasum -a 256"
  else
    echo ""
  fi
}
compute_sha256() {
  local file="$1"
  local cmd
  cmd="$(checksum_cmd)"
  [[ -n "$cmd" ]] || err "No sha256 checksum tool found (install sha256sum or shasum)."
  $cmd "$file" | awk '{print $1}'
}
pinned_sha256() {
  case "$FDB_VERSION/$1" in
    "7.3.79/FoundationDB-7.3.79_arm64.pkg") echo "5104ade94d1e1b62119f49e3e16d43bd9ffb8b5ec604b1730f46f680c0c1890e" ;;
    "7.3.79/FoundationDB-7.3.79_x86_64.pkg") echo "0bcd0f9430984ab72d7ba47f8ed95c85f14d237f3878ab1521feff14e074dbc4" ;;
    "7.3.79/foundationdb-clients_7.3.79-1_aarch64.deb") echo "52de6931803c322e131c5e84cebb35d647237ef51a7df3df6fbe32b9b971e7fb" ;;
    "7.3.79/foundationdb-clients_7.3.79-1_amd64.deb") echo "52cc22565c42e7eb60c08f395a0626483735c311be0d80b7c035ac8e328e2fff" ;;
    "7.3.79/foundationdb-server_7.3.79-1_aarch64.deb") echo "d92ecf9ebb5cba4b4c06ee3c74c44d31871957a1fb35a1efb662836ae7c87025" ;;
    "7.3.79/foundationdb-server_7.3.79-1_amd64.deb") echo "f85a4126a76919a4dd6194e69bc29200d0d4fa3d7b5261e7eb91c090b7fdba55" ;;
    "7.3.81/FoundationDB-7.3.81_arm64.pkg") echo "cfa81beae6ac36410f3110f832b582f820cea4f43d7dbf0cb60a24da1824c56f" ;;
    "7.3.81/FoundationDB-7.3.81_x86_64.pkg") echo "5718fc8cce59ee11e538c3a3c54f3224a362c4cfc7cfcf1415c5de6956b50c60" ;;
    "7.3.81/foundationdb-clients_7.3.81-1_aarch64.deb") echo "7b6437e23137672a576ce0cdbefb5d866cd32aac1ed5e0d88be76dc6bd493035" ;;
    "7.3.81/foundationdb-clients_7.3.81-1_amd64.deb") echo "28bb8291c6b32647d1149286cd2b6b5204360833a42e39e7799d80be57cbfa87" ;;
    "7.3.81/foundationdb-server_7.3.81-1_aarch64.deb") echo "61fef33b59db860d421bf8fec4586e29fa2960de4509ab49c508cbc4ed4bdc0a" ;;
    "7.3.81/foundationdb-server_7.3.81-1_amd64.deb") echo "232370c0be6c185c8a2c3225f61a56d7fe37c7bb9a197f94a23ee0dda6820ef4" ;;
    "7.4.10/FoundationDB-7.4.10_arm64.pkg") echo "99c4725204ff1f67bd144575a75b5c5b307caa519bb61be58b29d60299676b2b" ;;
    "7.4.10/FoundationDB-7.4.10_x86_64.pkg") echo "299d78bf7493321425e4882e3a0994655341944eea5ceb4e739aa126afd75853" ;;
    "7.4.10/foundationdb-clients_7.4.10-1_aarch64.deb") echo "b5c2c7ac407bfdb07f74313e8f56973fffe64a527a2f93b190d563c6a13783c8" ;;
    "7.4.10/foundationdb-clients_7.4.10-1_amd64.deb") echo "0ea71ffd3da3a346dd8a7efc71b729ea36a2b9a6e8ae2bac97f6684211009ac9" ;;
    "7.4.10/foundationdb-server_7.4.10-1_aarch64.deb") echo "eb9a3e704840399ada7224df6e4b117af5db0e005b327e72121479303ec004fd" ;;
    "7.4.10/foundationdb-server_7.4.10-1_amd64.deb") echo "6ef9c593ca9ff8ba4e74bc6ebbb38f05b0e4b7d499ec98a7dfefda9907d32341" ;;
    "8.0.1/FoundationDB-8.0.1_arm64.pkg") echo "3db18e13f22d097b054ac5ccdf12025424b971bfe13e36ead8bb59a70e438ee3" ;;
    "8.0.1/FoundationDB-8.0.1_x86_64.pkg") echo "fd740cb1c79952ad702660bbdd384091564af9d94018c4399f091d30b020758b" ;;
    "8.0.1/foundationdb-clients_8.0.1-1_aarch64.deb") echo "14542ae2a383c4615456065261bbc68b5c5f1d21a8f0869dd08e4ba40679631e" ;;
    "8.0.1/foundationdb-clients_8.0.1-1_amd64.deb") echo "8b76d1a786ff271ffd76beca7532c8aaf0a045875faf6b1a12f7c408cacc0b54" ;;
    "8.0.1/foundationdb-server_8.0.1-1_aarch64.deb") echo "fb3c5f6ee668cc7b171791db9aab375b06841cb4c31544e95d5ccf7c66563af6" ;;
    "8.0.1/foundationdb-server_8.0.1-1_amd64.deb") echo "fcaa2386f9116d8780dc0767b774e917473969c92a6998062f0045eb4574e887" ;;
    *) return 1 ;;
  esac
}
validate_pinned_version() {
  case "$FDB_VERSION" in
    7.3.79|7.3.81|7.4.10|8.0.1) ;;
    *) err "No pinned SHA-256 checksums for FoundationDB version $FDB_VERSION." ;;
  esac
}
verify_checksum() {
  local file="$1"
  local expected
  expected="$(pinned_sha256 "$(basename "$file")")" || err "No pinned SHA-256 checksum for FoundationDB $FDB_VERSION artifact $(basename "$file")."

  local actual
  actual=$(compute_sha256 "$file")

  if [[ "$expected" != "$actual" ]]; then
    err "Checksum mismatch for $(basename "$file") (expected $expected, got $actual)"
  fi

  log "Checksum verified for $(basename "$file")"
}

get_release_package() {
  local url="$1" destination="$2"
  local package="${destination##*/}"
  local cached="$PACKAGE_CACHE_DIR/$package"
  # Verify the private copy that will be extracted, including on a CI cache hit.
  if [[ -f "$cached" ]] && cp "$cached" "$destination" && (verify_checksum "$destination" >/dev/null 2>&1); then
    log "Using checksum-verified cached package $package"
    return
  fi

  log "Downloading $package from FoundationDB releases"
  curl -fsSL --retry 5 --retry-delay 2 --retry-all-errors "$url" -o "$destination"
  verify_checksum "$destination"

  local staged
  if ! mkdir -p "$PACKAGE_CACHE_DIR" || ! staged="$(mktemp "$PACKAGE_CACHE_DIR/.download.XXXXXX")"; then
    warn "Could not cache $package"
    return
  fi
  if ! cp "$destination" "$staged" || ! mv -f "$staged" "$cached"; then
    rm -f -- "$staged"
    warn "Could not cache $package"
  fi
}

safe_copy() {
  # Usage: safe_copy <src> <dst_dir>
  local src
  local dst_dir
  local dst
  src="$1"
  dst_dir="$2"
  dst="$dst_dir/$(basename -- "$src")"
  if [[ -e "$dst" ]] && [[ "$src" -ef "$dst" ]]; then
    debug "Skip copy: $dst is already the same file as $src"
    return 0
  fi
  cp -f "$src" "$dst_dir/" 2>/dev/null || true
}

discard_existing_bundle() {
  rm -f "$BIN_DIR/fdbserver" "$BIN_DIR/fdbcli" "$BIN_DIR/fdbbackup" "$BIN_DIR/fdbrestore" "$BIN_DIR/backup_agent"
  shopt -s nullglob
  rm -f "$LIB_DIR"/libfdb_c.*
  shopt -u nullglob
}

install_recovery_tools() {
  local backup="$1" agent="$2"
  [[ -x "$backup" && -x "$agent" ]] ||
    err "Recovery programs are missing from the verified FoundationDB client package"
  rm -f "$BIN_DIR/fdbbackup" "$BIN_DIR/fdbrestore" "$BIN_DIR/backup_agent"
  cp "$backup" "$BIN_DIR/fdbbackup"
  ln -s fdbbackup "$BIN_DIR/fdbrestore"
  if [[ "$backup" -ef "$agent" ]]; then
    ln -s fdbbackup "$BIN_DIR/backup_agent"
  else
    cp "$agent" "$BIN_DIR/backup_agent"
  fi
}

macos_pkg_arch() {
  case "$(uname -m)" in
    arm64|aarch64) echo "arm64" ;;
    x86_64|amd64)  echo "x86_64" ;;
    *) echo "arm64" ;; # default to arm64 on modern runners
  esac
}

install_macos() {
  local tmp
  tmp="$(mktemp -d)"
  # shellcheck disable=SC2064 # Expand now to capture the literal tmp path for RETURN trap
  trap "rm -rf -- '$tmp'" RETURN

  local arch
  arch="$(macos_pkg_arch)"
  local pkg="FoundationDB-${FDB_VERSION}_${arch}.pkg"
  local url="https://github.com/apple/foundationdb/releases/download/${FDB_VERSION}/${pkg}"

  get_release_package "$url" "$tmp/$pkg"

  # Expand meta-pkg
  pkgutil --expand-full "$tmp/$pkg" "$tmp/expanded"
  mkdir -p "$tmp/root"

  # Copy directory Payloads into $tmp/root (FoundationDB uses directory Payloads on macOS)
  while IFS= read -r dir; do
    log "Copying directory payload: $dir -> $tmp/root"
    if command -v rsync >/dev/null 2>&1; then
      rsync -a "$dir"/ "$tmp/root"/ || true
    else
      (cd "$dir" && tar -cf - .) | (cd "$tmp/root" && tar -xf -) || cp -R "$dir"/. "$tmp/root"/ || true
    fi
  done < <( (find "$tmp/expanded" -type d -name Payload 2>/dev/null) || true )

  if [[ "${FDB_INSTALL_RECOVERY_TOOLS:-0}" == "1" ]]; then
    local agent="$tmp/root/usr/local/foundationdb/backup_agent/backup_agent"
    install_recovery_tools "$agent" "$agent"
  fi

  # Copy binaries we know exist in the pkg layout
  if [[ -f "$tmp/root/usr/local/libexec/fdbserver" ]]; then
    safe_copy "$tmp/root/usr/local/libexec/fdbserver" "$BIN_DIR"
    chmod +x "$BIN_DIR/fdbserver" 2>/dev/null || true
    log "Installed fdbserver to $BIN_DIR"
  else
    err "Expected fdbserver not found under usr/local/libexec in expanded package."
  fi

  if [[ -f "$tmp/root/usr/local/bin/fdbcli" ]]; then
    safe_copy "$tmp/root/usr/local/bin/fdbcli" "$BIN_DIR"
    chmod +x "$BIN_DIR/fdbcli" 2>/dev/null || true
    log "Installed fdbcli to $BIN_DIR"
  else
    warn "fdbcli not found under usr/local/bin in expanded package (continuing)."
  fi

  # Copy client library
  shopt -s nullglob
  for lib in "$tmp/root"/usr/local/lib/libfdb_c.*; do
    safe_copy "$lib" "$LIB_DIR"
  done
  shopt -u nullglob

  if [[ "${VERBOSE:-0}" == "1" ]]; then
    log "Contents of $BIN_DIR:"
    ls -l "$BIN_DIR" || true
    log "Contents of $LIB_DIR:"
    ls -l "$LIB_DIR" || true
  fi

  log "FoundationDB installation complete (macOS)"
}

install_linux_from_deb() {
  local arch
  arch="${FDB_TARGET_ARCH:-$(uname -m)}"
  local deb_arch
  case "$arch" in
    x86_64|amd64|x64) deb_arch="amd64";;
    aarch64|arm64|arm64-v8a) deb_arch="aarch64";;
    *) err "Unsupported Linux arch: $arch";;
  esac

  local tmp
  tmp="$(mktemp -d)"
  # shellcheck disable=SC2064 # Expand now to capture the literal tmp path for RETURN trap
  trap "rm -rf -- '$tmp'" RETURN

  local base="https://github.com/apple/foundationdb/releases/download/${FDB_VERSION}"
  local clients_pkg="foundationdb-clients_${FDB_VERSION}-1_${deb_arch}.deb"
  local server_pkg="foundationdb-server_${FDB_VERSION}-1_${deb_arch}.deb"

  get_release_package "$base/$clients_pkg" "$tmp/$clients_pkg"
  get_release_package "$base/$server_pkg" "$tmp/$server_pkg"

  extract_deb() {
    local deb="$1"
    mkdir -p "$tmp/extract"
    (cd "$tmp/extract" && ar x "$deb")
    local data
    data=$(ls "$tmp/extract"/data.*)
    mkdir -p "$tmp/root"
    if [[ "$data" == *.xz ]]; then
      tar -C "$tmp/root" -xJf "$data"
    else
      tar -C "$tmp/root" -xzf "$data"
    fi
  }

  extract_deb "$tmp/$clients_pkg"
  extract_deb "$tmp/$server_pkg"

  if [[ "${FDB_INSTALL_RECOVERY_TOOLS:-0}" == "1" ]]; then
    local agent="$tmp/root/usr/bin/backup_agent"
    if [[ ! -x "$agent" ]]; then
      agent="$tmp/root/usr/lib/foundationdb/backup_agent/backup_agent"
    fi
    install_recovery_tools "$tmp/root/usr/bin/fdbbackup" "$agent"
  fi

  local server_found=0
  for candidate in \
    "$tmp/root/usr/bin/fdbserver" \
    "$tmp/root/usr/sbin/fdbserver" \
    "$tmp/root/usr/lib/foundationdb/fdbserver" \
    "$tmp/root/usr/libexec/fdbserver"; do
    if [[ -x "$candidate" ]]; then
      safe_copy "$candidate" "$BIN_DIR"
      chmod +x "$BIN_DIR/fdbserver" 2>/dev/null || true
      server_found=1
      break
    fi
  done

  local cli_found=0
  for candidate in \
    "$tmp/root/usr/bin/fdbcli" \
    "$tmp/root/usr/lib/foundationdb/fdbcli"; do
    if [[ -x "$candidate" ]]; then
      safe_copy "$candidate" "$BIN_DIR"
      chmod +x "$BIN_DIR/fdbcli" 2>/dev/null || true
      cli_found=1
      break
    fi
  done

  # Libraries may reside under a number of lib directories
  shopt -s nullglob
  local libs_found=0
  for lib in \
    "$tmp/root"/usr/lib*/libfdb_c.* \
    "$tmp/root"/usr/lib/foundationdb/libfdb_c.* \
    "$tmp/root"/usr/local/lib/libfdb_c.*; do
    if [[ -f "$lib" ]]; then
      safe_copy "$lib" "$LIB_DIR"
      libs_found=1
    fi
  done
  shopt -u nullglob

  if [[ "$server_found" -ne 1 ]]; then
    warn "fdbserver binary not found in extracted packages"
    return 1
  fi

  if [[ "$cli_found" -ne 1 ]]; then
    warn "fdbcli binary not found in extracted packages"
  fi

  if [[ "$libs_found" -ne 1 ]]; then
    warn "libfdb_c library not found in extracted packages"
  fi

  log "Installed FoundationDB binaries into $BIN_DIR"
}

install_linux() {
  install_linux_from_deb
}

main() {
  validate_pinned_version

  debug "System: $(uname -a)"
  debug "Arch: $(uname -m)"
  debug "OS: $(uname -s)"
  debug "PATH: $PATH"
  debug "BIN_DIR: $BIN_DIR"
  debug "LIB_DIR: $LIB_DIR"

  discard_existing_bundle

  case "$(uname -s)" in
    Darwin) install_macos ;;
    Linux) install_linux ;;
    MINGW*|MSYS*|CYGWIN*)
      err "Windows CLI bundling is unavailable until FoundationDB release artifacts and SHA-256 checksums are pinned."
      ;;
    *) err "Unsupported OS: $(uname -s)" ;;
  esac

  if [[ "$(uname -s)" == "Darwin" ]]; then
    if [[ ! -x "$BIN_DIR/fdbserver" ]]; then
      err "fdbserver not installed to $BIN_DIR on macOS."
    fi
  fi

  if [[ ! -x "$BIN_DIR/fdbserver" ]]; then
    warn "fdbserver still missing from $BIN_DIR; dumping diagnostics"
    command -v fdbserver || true
    err "fdbserver not installed. Please install FoundationDB and ensure fdbserver is available."
  fi

  # Inventory what we ended up with
  if [[ "${VERBOSE:-0}" == "1" ]]; then
    log "Contents of $BIN_DIR:"
    ls -l "$BIN_DIR" || true
    log "Contents of $LIB_DIR:"
    ls -l "$LIB_DIR" || true
  fi

  log "FoundationDB installation complete"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
