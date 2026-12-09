#!/usr/bin/env bash
set -euo pipefail

repository_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exchange="$repository_root/.github/scripts/exchange-gradle-task-cache.sh"
test_root=$(mktemp -d)
trap 'rm -rf -- "$test_root"' EXIT

first_key=11111111111111111111111111111111
second_key=22222222222222222222222222222222
link_key=33333333333333333333333333333333
source_cache="$test_root/build-home/caches/build-cache-1"
publish_cache="$test_root/publish-home/caches/build-cache-1"
artifacts="$test_root/downloads"
first_shard="$artifacts/publish-gradle-task-cache-v1-ARM64-0"
second_shard="$artifacts/publish-gradle-task-cache-v1-ARM64-1"

mkdir -p "$source_cache" "$publish_cache" "$second_shard"
echo 'already cached' > "$publish_cache/$first_key"
echo 'first build result' > "$source_cache/$first_key"
echo 'Gradle runner lock' > "$source_cache/build-cache-1.lock"
ln -s "$source_cache/$first_key" "$source_cache/$link_key"
GRADLE_USER_HOME="$test_root/build-home" bash "$exchange" export "$first_shard"
test -f "$first_shard/$first_key"
test ! -e "$first_shard/build-cache-1.lock"
test ! -e "$first_shard/$link_key"

echo 'second build result' > "$second_shard/$second_key"
cp "$first_shard/$first_key" "$second_shard/$first_key"
GRADLE_USER_HOME="$test_root/publish-home" bash "$exchange" import "$artifacts"
grep -Fx 'already cached' "$publish_cache/$first_key"
grep -Fx 'second build result' "$publish_cache/$second_key"
GRADLE_USER_HOME="$test_root/publish-home" bash "$exchange" import "$test_root/missing-download"
echo 'Gradle task cache exchange tests passed'
