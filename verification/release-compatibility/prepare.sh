#!/usr/bin/env bash
set -euo pipefail

# Builds the same probe against two independent source and dependency graphs.
root=$(cd "$(dirname "$0")/../.." && pwd)
probe="$root/verification/release-compatibility"
work=${1:?Pass a working directory}
phase=${2:-both}
mkdir -p "$work"
work=$(cd "$work" && pwd)
release=${3:-0.14.0}
case "$release" in
    0.14.0) expected_release=f8adb32478f487cb39fe4807db7146a16e5da0a2 ;;
    0.15.0) expected_release=e355801f33f456a617345c2b0c7b515179be4633 ;;
    *) echo "Unsupported compatibility release: $release" >&2; exit 2 ;;
esac
if [[ $(git -C "$root" rev-parse "$release^{commit}") != "$expected_release" ]]; then
    echo "Expected Maryk $release at $expected_release" >&2
    exit 1
fi

prepare() {
    local checkout="$work/$1"
    if [[ -e "$checkout" ]]; then
        echo "Snapshot already exists at $checkout. Use a fresh work directory to avoid testing stale sources." >&2
        exit 1
    fi
    mkdir "$checkout"
    if [[ "$1" == released ]]; then
        git -C "$root" archive "$release" | tar -xf - -C "$checkout"
    else
        # Snapshot working bytes, including new files and symlinks. Skip tracked
        # deletions and avoid launching mkdir and cp separately for each file.
        git -C "$root" ls-files -z --cached --others --exclude-standard |
            while IFS= read -r -d '' name; do
                if [[ -f "$root/$name" || -L "$root/$name" ]]; then
                    printf '%s\0' "$name"
                fi
            done |
            tar -C "$root" --null --no-recursion -cf - -T - | tar -xf - -C "$checkout"
    fi
    if [[ "$phase" == browser-* ]]; then
        local browser_sources="$checkout/store/indexeddb/src/jsTest/kotlin/maryk/releasecompat"
        mkdir -p "$browser_sources"
        cp "$probe/ReleaseRecords.kt" "$probe/BrowserProbe.kt" "$browser_sources/"
        (
            cd "$checkout"
            echo "Building the $1 IndexedDB compatibility probe"
            ./gradlew --quiet --console=plain --max-workers=2 --dependency-verification=strict --no-daemon --no-parallel \
                -Dorg.gradle.jvmargs="-Dfile.encoding=UTF-8 -Xms256m -Xmx4g -XX:MaxMetaspaceSize=1g -XX:+UseParallelGC" \
                -Pkotlin.compiler.execution.strategy=in-process \
                :store:indexeddb:jsTestTestDevelopmentExecutableCompileSync kotlinNpmInstall
        )
        printf '%s\n' "$release" > "$checkout/release-compatibility-version.txt"
        return
    fi
    local module="$checkout/store/remote"
    local sources="$module/src/jvmTest/kotlin/maryk/releasecompat"
    mkdir -p "$sources"
    local args=(--quiet --console=plain --max-workers=4 --dependency-verification=strict)
    if [[ "$phase" == combined* ]]; then
        cp "$probe/CombinedRecoveryProbe.kt" "$sources/"
        if [[ "$1" == released ]]; then
            # Only older releases lack this fixture. A second copy declares the same class.
            local proxy=store/remote/src/jvmTest/kotlin/maryk/datastore/remote/LoopbackRemoteFaultProxy.kt
            if [[ ! -f "$checkout/$proxy" ]]; then
                cp "$root/$proxy" "$sources/"
            fi
        else
            cp "$probe/ReceiptRecoveryBoundaryProbe.kt" "$sources/"
        fi
        args+=(-Pmaryk.combinedRecoveryProbe)
    else
        cp "$probe/ReleaseRecords.kt" "$probe/JvmProbe.kt" "$sources/"
        if [[ "$1" == candidate ]]; then
            cp "$probe/CandidateV2Archive.kt" "$sources/"
        fi
    fi
    if ! grep -q 'tasks.register("releaseCompatibilityClasspath")' "$module/build.gradle.kts"; then
        cat "$probe/jvm-probe.gradle.kts" >> "$module/build.gradle.kts"
    fi
    (
        cd "$checkout"
        ./gradlew "${args[@]}" :store:remote:releaseCompatibilityClasspath
    )
    printf '%s\n' "$release" > "$checkout/release-compatibility-version.txt"
}

case "$phase" in
    released|candidate) prepare "$phase" ;;
    browser-released|browser-candidate) prepare "${phase#browser-}" ;;
    combined-released|combined-candidate) prepare "${phase#combined-}" ;;
    both|browser-both|combined) prepare released; prepare candidate ;;
    *) echo "Unknown build phase: $phase" >&2; exit 2 ;;
esac
