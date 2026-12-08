#!/usr/bin/env bash
set -euo pipefail

# Builds the same probe against two independent source and dependency graphs.
root=$(cd "$(dirname "$0")/../.." && pwd)
probe="$root/verification/release-compatibility"
work=${1:?Pass a working directory}
phase=${2:-both}
mkdir -p "$work"
work=$(cd "$work" && pwd)
release=0.14.0
expected_release=f8adb32478f487cb39fe4807db7146a16e5da0a2
if [[ $(git -C "$root" rev-parse "$release^{commit}") != "$expected_release" ]]; then
    echo "Expected Maryk $release at $expected_release" >&2
    exit 1
fi

prepare() {
    local checkout="$work/$1"
    if [[ ! -d "$checkout" ]]; then
        mkdir "$checkout"
        if [[ "$1" == released ]]; then
            git -C "$root" archive "$release" | tar -xf - -C "$checkout"
        else
            python3 - "$root" "$checkout" <<'PY'
import shutil
import subprocess
import sys
from pathlib import Path
source, destination = map(Path, sys.argv[1:])
paths = subprocess.check_output(
    ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=source,
)
for name in sorted(set(paths.decode().split("\0")) - {""}):
    original = source / name
    if original.is_file() or original.is_symlink():
        copied = destination / name
        copied.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(original, copied, follow_symlinks=False)
PY
        fi
    fi
    if [[ "$phase" == browser-* ]]; then
        local browser_sources="$checkout/store/indexeddb/src/jsTest/kotlin/maryk/releasecompat"
        mkdir -p "$browser_sources"
        cp "$probe/ReleaseRecords.kt" "$probe/BrowserProbe.kt" "$browser_sources/"
        (
            cd "$checkout"
            ./gradlew --quiet --console=plain --max-workers=4 --dependency-verification=strict :store:indexeddb:jsTestTestDevelopmentExecutableCompileSync kotlinNpmInstall
        )
        return
    fi
    local module="$checkout/store/remote"
    local sources="$module/src/jvmTest/kotlin/maryk/releasecompat"
    mkdir -p "$sources"
    local args=(--quiet --console=plain --max-workers=4 --dependency-verification=strict)
    if [[ "$phase" == combined* ]]; then
        cp "$probe/CombinedRecoveryProbe.kt" "$sources/"
        if [[ "$1" == released ]]; then
            cp "$root/store/remote/src/jvmTest/kotlin/maryk/datastore/remote/LoopbackRemoteFaultProxy.kt" "$sources/"
        else
            cp "$probe/ReceiptRecoveryBoundaryProbe.kt" "$sources/"
        fi
        args+=(-Pmaryk.combinedRecoveryProbe)
    else
        cp "$probe/ReleaseRecords.kt" "$probe/JvmProbe.kt" "$sources/"
    fi
    if ! grep -q 'tasks.register("releaseCompatibilityClasspath")' "$module/build.gradle.kts"; then
        cat "$probe/jvm-probe.gradle.kts" >> "$module/build.gradle.kts"
    fi
    (
        cd "$checkout"
        ./gradlew "${args[@]}" :store:remote:releaseCompatibilityClasspath
    )
}

case "$phase" in
    released|candidate) prepare "$phase" ;;
    browser-released|browser-candidate) prepare "${phase#browser-}" ;;
    combined-released|combined-candidate) prepare "${phase#combined-}" ;;
    both|browser-both|combined) prepare released; prepare candidate ;;
    *) echo "Unknown build phase: $phase" >&2; exit 2 ;;
esac
