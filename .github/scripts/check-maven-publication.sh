#!/usr/bin/env bash
set -euo pipefail

: "${GITHUB_OUTPUT:?GITHUB_OUTPUT must be set}"
version=$(sed -nE 's/^[[:space:]]*version[[:space:]]*=[[:space:]]*"([^"]+)"[[:space:]]*$/\1/p' build.gradle.kts)
if [[ ! "$version" =~ ^[0-9][A-Za-z0-9._-]*$ ]]; then
  echo 'Could not read the Maven publication version from build.gradle.kts' >&2
  exit 1
fi

should_publish=true
if [[ "$version" != *-SNAPSHOT ]]; then
  # Match the core artifacts required by verify-installer-publication.sh.
  # This script also runs from git show | bash in the publish workflow.
  checks=(maryk-core.pom maryk-core.module maryk-core-jvm.pom maryk-core-jvm.module maryk-core-jvm.jar)
  missing=()
  for check in "${checks[@]}"; do
    artifact=${check%.*}
    file="$artifact-$version.${check##*.}"
    url="https://repo.maven.apache.org/maven2/io/maryk/$artifact/$version/$file"
    status=$(curl --head --silent --show-error --retry 3 --connect-timeout 10 --max-time 20 \
      --output /dev/null --write-out '%{http_code}' "$url")
    case "$status" in
      200) ;;
      404) missing+=("$file") ;;
      *) echo "Could not check Maven Central for $file (HTTP $status)" >&2; exit 1 ;;
    esac
  done
  if (( ${#missing[@]} == 0 )); then
    should_publish=false
    message="Maven Central has the Maryk $version core metadata and JVM binary. Skipping publication."
    echo "$message"
    if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
      printf '%s\n' "$message" >> "$GITHUB_STEP_SUMMARY"
    fi
  elif (( ${#missing[@]} < ${#checks[@]} )); then
    echo "Incomplete Maryk $version publication on Maven Central. Missing ${missing[*]}" >&2
    exit 1
  fi
fi

printf 'should_publish=%s\n' "$should_publish" >> "$GITHUB_OUTPUT"
