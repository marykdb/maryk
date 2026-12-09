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
  available=0
  for artifact in maryk-core maryk-core-jvm; do
    url="https://repo.maven.apache.org/maven2/io/maryk/$artifact/$version/$artifact-$version.pom"
    status=$(curl --silent --show-error --retry 3 --connect-timeout 10 --max-time 20 \
      --output /dev/null --write-out '%{http_code}' "$url")
    case "$status" in
      200) available=$((available + 1)) ;;
      404) ;;
      *) echo "Could not check Maven Central for $artifact $version (HTTP $status)" >&2; exit 1 ;;
    esac
  done
  case "$available" in
    2)
      should_publish=false
      message="Maven Central already has Maryk $version. Skipping publication."
      echo "$message"
      if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
        printf '%s\n' "$message" >> "$GITHUB_STEP_SUMMARY"
      fi
      ;;
    1)
      echo "Maven Central has only one of the checked artifacts for Maryk $version" >&2
      exit 1
      ;;
  esac
fi

printf 'should_publish=%s\n' "$should_publish" >> "$GITHUB_OUTPUT"
