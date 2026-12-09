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
            git -C "$root" ls-files -z --cached --others --exclude-standard |
                while IFS= read -r -d '' name; do
                    source="$root/$name"
                    if [[ -f "$source" || -L "$source" ]]; then
                        destination="$checkout/$name"
                        mkdir -p "${destination%/*}"
                        cp -pP "$source" "$destination"
                    fi
                done
        fi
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
