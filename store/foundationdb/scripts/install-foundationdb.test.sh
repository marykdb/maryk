#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALLER="$SCRIPT_DIR/install-foundationdb.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "$TEST_ROOT"' EXIT

FAKE_BIN="$TEST_ROOT/fake-bin"
ISOLATED_ROOT="$TEST_ROOT/repo"
ISOLATED_SCRIPTS="$ISOLATED_ROOT/store/foundationdb/scripts"
mkdir -p "$FAKE_BIN" "$ISOLATED_SCRIPTS"
cp "$INSTALLER" "$ISOLATED_SCRIPTS/install-foundationdb.sh"

cat > "$FAKE_BIN/uname" <<'EOF'
#!/usr/bin/env bash
case "${1:-}" in
  -s) echo "${FAKE_UNAME_OS:-Darwin}" ;;
  -m) echo "${FAKE_UNAME_ARCH:-arm64}" ;;
  *) echo "${FAKE_UNAME_OS:-Darwin}" ;;
esac
EOF

cat > "$FAKE_BIN/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

output=""
url=""
while [[ $# -gt 0 ]]; do
  if [[ "$1" == "-o" ]]; then
    output="$2"
    shift 2
  elif [[ "$1" == http* ]]; then
    url="$1"
    shift
  else
    shift
  fi
done

[[ "$url" == *.sha256 ]] && exit 22
printf '%s' "${FAKE_DOWNLOADED_CONTENT:-untrusted artifact}" > "$output"
EOF

cat > "$FAKE_BIN/pkgutil" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

destination="$3"
payload="$destination/FoundationDB.pkg/Payload/usr/local"
mkdir -p "$payload/libexec" "$payload/bin" "$payload/lib"
printf '#!/usr/bin/env bash\n' > "$payload/libexec/fdbserver"
printf '#!/usr/bin/env bash\n' > "$payload/bin/fdbcli"
printf 'library' > "$payload/lib/libfdb_c.dylib"
chmod +x "$payload/libexec/fdbserver" "$payload/bin/fdbcli"
EOF

chmod +x "$FAKE_BIN/uname" "$FAKE_BIN/curl" "$FAKE_BIN/pkgutil"

if output="$(PATH="$FAKE_BIN:/usr/bin:/bin" bash "$ISOLATED_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected installer to reject an unverified downloaded artifact, but it succeeded." >&2
  exit 1
fi

grep -Fq 'Checksum mismatch' <<< "$output" || {
  echo "Expected a checksum mismatch failure, got:" >&2
  echo "$output" >&2
  exit 1
}

cat > "$FAKE_BIN/fdbserver" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
chmod +x "$FAKE_BIN/fdbserver"

if output="$(FDB_VERSION=7.3.76 FAKE_UNAME_OS=Linux FAKE_UNAME_ARCH=x86_64 PATH="$FAKE_BIN:/usr/bin:/bin" bash "$ISOLATED_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected an unpinned version to be rejected before linking fdbserver from PATH." >&2
  exit 1
fi
grep -Fq 'No pinned SHA-256 checksums for FoundationDB version 7.3.76' <<< "$output" || {
  echo "Expected a version pin failure before PATH linking, got:" >&2
  echo "$output" >&2
  exit 1
}

# A system binary on PATH has no release-artifact checksum provenance, so it
# must not be copied into the CLI bundle.
PATH_ROOT="$TEST_ROOT/path-repo"
PATH_SCRIPTS="$PATH_ROOT/store/foundationdb/scripts"
mkdir -p "$PATH_SCRIPTS"
cp "$INSTALLER" "$PATH_SCRIPTS/install-foundationdb.sh"
if output="$(FAKE_UNAME_OS=Linux FAKE_UNAME_ARCH=x86_64 PATH="$FAKE_BIN:/usr/bin:/bin" bash "$PATH_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected an unverified PATH FoundationDB binary to be rejected, but it succeeded." >&2
  exit 1
fi
grep -Fq 'Checksum mismatch' <<< "$output" || {
  echo "Expected trusted-download checksum failure instead of PATH reuse, got:" >&2
  echo "$output" >&2
  exit 1
}

if output="$(FDB_TARGET_ARCH=arm64 FAKE_UNAME_OS=Linux FAKE_UNAME_ARCH=x86_64 PATH="$FAKE_BIN:/usr/bin:/bin" bash "$PATH_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected the cross-target ARM64 artifact to fail checksum verification in the fixture." >&2
  exit 1
fi
grep -Fq 'foundationdb-clients_8.0.1-1_aarch64.deb' <<< "$output" || {
  echo "Expected FDB_TARGET_ARCH=arm64 to select the ARM64 FoundationDB package, got:" >&2
  echo "$output" >&2
  exit 1
}

while read -r artifact expected; do
  actual="$(bash -c 'source "$1"; pinned_sha256 "$2"' _ "$INSTALLER" "$artifact")"
  [[ "$actual" == "$expected" ]] || {
    echo "Unexpected pinned checksum for $artifact: $actual" >&2
    exit 1
  }
done <<'EOF'
FoundationDB-8.0.1_arm64.pkg 3db18e13f22d097b054ac5ccdf12025424b971bfe13e36ead8bb59a70e438ee3
FoundationDB-8.0.1_x86_64.pkg fd740cb1c79952ad702660bbdd384091564af9d94018c4399f091d30b020758b
foundationdb-clients_8.0.1-1_aarch64.deb 14542ae2a383c4615456065261bbc68b5c5f1d21a8f0869dd08e4ba40679631e
foundationdb-clients_8.0.1-1_amd64.deb 8b76d1a786ff271ffd76beca7532c8aaf0a045875faf6b1a12f7c408cacc0b54
foundationdb-server_8.0.1-1_aarch64.deb fb3c5f6ee668cc7b171791db9aab375b06841cb4c31544e95d5ccf7c66563af6
foundationdb-server_8.0.1-1_amd64.deb fcaa2386f9116d8780dc0767b774e917473969c92a6998062f0045eb4574e887
EOF

# FoundationDB 8 packages can use one executable for all three recovery tools.
# Reinstalling from a bundle with a separate agent must replace the alias.
RECOVERY_ROOT="$TEST_ROOT/recovery"
mkdir -p "$RECOVERY_ROOT/bin"
printf '#!/usr/bin/env bash\nexit 0\n' > "$RECOVERY_ROOT/fdbbackup"
printf '#!/usr/bin/env bash\nexit 1\n' > "$RECOVERY_ROOT/separate-agent"
chmod +x "$RECOVERY_ROOT/fdbbackup" "$RECOVERY_ROOT/separate-agent"
ln -s fdbbackup "$RECOVERY_ROOT/backup_agent"
bash -c 'source "$1"; BIN_DIR="$2/bin"; install_recovery_tools "$2/fdbbackup" "$2/backup_agent"' _ "$INSTALLER" "$RECOVERY_ROOT"
[[ "$RECOVERY_ROOT/bin/backup_agent" -ef "$RECOVERY_ROOT/bin/fdbbackup" ]]
[[ "$RECOVERY_ROOT/bin/fdbrestore" -ef "$RECOVERY_ROOT/bin/fdbbackup" ]]
bash -c 'source "$1"; BIN_DIR="$2/bin"; install_recovery_tools "$2/fdbbackup" "$2/separate-agent"' _ "$INSTALLER" "$RECOVERY_ROOT"
cmp "$RECOVERY_ROOT/separate-agent" "$RECOVERY_ROOT/bin/backup_agent"
cmp "$RECOVERY_ROOT/fdbbackup" "$RECOVERY_ROOT/bin/fdbbackup"

if bash -c 'source "$1"; pinned_sha256 unsupported-artifact' _ "$INSTALLER" >/dev/null; then
  echo "Expected an unknown artifact to have no pinned checksum." >&2
  exit 1
fi

if FDB_VERSION=7.3.76 bash -c 'source "$1"; pinned_sha256 FoundationDB-7.3.76_arm64.pkg' _ "$INSTALLER" >/dev/null; then
  echo "Expected an unpinned FoundationDB version to be rejected." >&2
  exit 1
fi

unknown_artifact="$TEST_ROOT/FoundationDB-7.3.76_arm64.pkg"
printf 'artifact' > "$unknown_artifact"
if output="$(FDB_VERSION=7.3.76 bash -c 'source "$1"; verify_checksum "$2"' _ "$INSTALLER" "$unknown_artifact" 2>&1)"; then
  echo "Expected verification to reject an unpinned FoundationDB version." >&2
  exit 1
fi
grep -Fq 'No pinned SHA-256 checksum' <<< "$output" || {
  echo "Expected an unpinned checksum failure, got:" >&2
  echo "$output" >&2
  exit 1
}

# Cached CLI binaries have no release-artifact checksum provenance. They must
# be discarded instead of silently reused.
CACHED_ROOT="$TEST_ROOT/cached-repo"
CACHED_SCRIPTS="$CACHED_ROOT/store/foundationdb/scripts"
CACHED_BIN="$CACHED_ROOT/store/foundationdb/bin"
mkdir -p "$CACHED_SCRIPTS" "$CACHED_BIN"
cp "$INSTALLER" "$CACHED_SCRIPTS/install-foundationdb.sh"
printf '#!/usr/bin/env bash\nexit 0\n' > "$CACHED_BIN/fdbserver"
chmod +x "$CACHED_BIN/fdbserver"

if output="$(PATH="$FAKE_BIN:/usr/bin:/bin" bash "$CACHED_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected an unverified cached FoundationDB bundle to be rejected, but it succeeded." >&2
  exit 1
fi
grep -Fq 'Checksum mismatch' <<< "$output" || {
  echo "Expected trusted-download checksum failure instead of cached bundle reuse, got:" >&2
  echo "$output" >&2
  exit 1
}

# Even a forged manifest cannot make arbitrary cached binaries reusable.
printf '#!/usr/bin/env bash\nexit 0\n' > "$CACHED_BIN/fdbserver"
chmod +x "$CACHED_BIN/fdbserver"
printf 'version 8.0.1\n%s fdbserver\n' "$(shasum -a 256 "$CACHED_BIN/fdbserver" | awk '{print $1}')" > "$CACHED_BIN/.maryk-foundationdb-integrity"
if output="$(PATH="$FAKE_BIN:/usr/bin:/bin" bash "$CACHED_SCRIPTS/install-foundationdb.sh" 2>&1)"; then
  echo "Expected a forged cached FoundationDB bundle to be rejected, but it succeeded." >&2
  exit 1
fi
grep -Fq 'Checksum mismatch' <<< "$output" || {
  echo "Expected forged cached bundle to fall through to trusted download, got:" >&2
  echo "$output" >&2
  exit 1
}

# Only a cached release package that still matches the pinned digest can skip the download.
PACKAGE_TEST_ROOT="$TEST_ROOT/packages"
mkdir -p "$PACKAGE_TEST_ROOT/cache" "$PACKAGE_TEST_ROOT/extract"
printf 'damaged fixture' > "$PACKAGE_TEST_ROOT/cache/release.pkg"
PATH="$FAKE_BIN:/usr/bin:/bin" bash -s -- "$INSTALLER" "$PACKAGE_TEST_ROOT" <<'EOF'
source "$1"
PACKAGE_CACHE_DIR="$2/cache"
destination="$2/extract/release.pkg"
export FAKE_DOWNLOADED_CONTENT='pinned fixture'
fixture_digest=$(printf '%s' "$FAKE_DOWNLOADED_CONTENT" | shasum -a 256 | awk '{print $1}')
pinned_sha256() { printf '%s\n' "$fixture_digest"; }
get_release_package 'https://unused.invalid/release.pkg' "$destination" > "$2/refresh.log"
grep -Fq 'Downloading release.pkg' "$2/refresh.log"
cmp "$destination" "$PACKAGE_CACHE_DIR/release.pkg"
[[ $(cat "$destination") == 'pinned fixture' ]]

curl() { return 1; }
rm "$destination"
get_release_package 'https://unused.invalid/release.pkg' "$destination" > "$2/reuse.log"
grep -Fq 'Using checksum-verified cached package release.pkg' "$2/reuse.log"
cmp "$destination" "$PACKAGE_CACHE_DIR/release.pkg"
EOF
