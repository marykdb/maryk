#!/usr/bin/env bash
set -euo pipefail

mode=${1:?Expected export or import}
artifact_dir=${2:?Expected a cache artifact directory}
cache_dir=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/build-cache-1

copy_entries() {
  local source=$1 destination=$2 entry key
  for entry in "$source"/*; do
    key=${entry##*/}
    # Gradle stores compressed task results under their input hash. Leave cache
    # locks, usage metadata and other Gradle User Home state on their own runner.
    if [[ "$key" =~ ^[0-9a-f]{32}$ && -f "$entry" && ! -L "$entry" && ! -e "$destination/$key" ]]; then
      cp "$entry" "$destination/$key.incoming"
      mv "$destination/$key.incoming" "$destination/$key"
      count=$((count + 1))
    fi
  done
}

count=0
case "$mode" in
  export)
    mkdir -p "$artifact_dir"
    copy_entries "$cache_dir" "$artifact_dir"
    ;;
  import)
    mkdir -p "$cache_dir"
    copy_entries "$artifact_dir" "$cache_dir"
    for shard in "$artifact_dir"/publish-gradle-task-cache-v1-*; do
      if [[ -d "$shard" && ! -L "$shard" ]]; then
        copy_entries "$shard" "$cache_dir"
      fi
    done
    ;;
  *)
    echo "Unknown Gradle task cache operation: $mode" >&2
    exit 2
    ;;
esac
echo "Gradle task cache $mode copied $count entries"
