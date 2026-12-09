#!/usr/bin/env bash
set -euo pipefail

dependencies=${1:?Pass the Kotlin/Native dependencies directory}
toolchain=aarch64-unknown-linux-gnu-gcc-8.3.0-glibc-2.25-kernel-4.9-2
checksum=a026ede10b5dc2f2dcba91115338040ba62558ca14cf1a18cfba50768b245385
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
archive="$work/$toolchain.tar.gz"

# Pin the glibc 2.25 sysroot used by Kotlin/Native 2.5.0 for the comparator ABI.
curl --fail --location --retry 3 "https://download.jetbrains.com/kotlin/native/$toolchain.tar.gz" -o "$archive"
printf '%s  %s\n' "$checksum" "$archive" | shasum -a 256 -c -
mkdir -p "$dependencies"
tar -xzf "$archive" -C "$dependencies"
test -d "$dependencies/$toolchain/aarch64-unknown-linux-gnu/sysroot"
