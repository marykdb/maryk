#!/usr/bin/env bash
set -euo pipefail

repository_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
test_root=$(mktemp -d)
trap 'rm -rf -- "$test_root"' EXIT
mkdir "$test_root/bin"
cat > "$test_root/bin/curl" <<'CURL'
#!/usr/bin/env bash
set -euo pipefail
url=${!#}
echo "$url" >> "$REQUESTS"
if [[ -n "${MISSING_FILE:-}" && "$url" == */"$MISSING_FILE" ]]; then
  printf '404'
  exit 0
fi
case "$url" in
  */maryk-core-jvm/*) printf '%s' "$JVM_STATUS" ;;
  */maryk-core/*) printf '%s' "$CORE_STATUS" ;;
  *) exit 2 ;;
esac
CURL
chmod +x "$test_root/bin/curl"

check_version() (
  cd "$test_root"
  printf 'version = "%s"\n' "$1" > build.gradle.kts
  : > output
  : > requests
  env PATH="$test_root/bin:$PATH" GITHUB_OUTPUT=output REQUESTS=requests \
    CORE_STATUS="$2" JVM_STATUS="$3" MISSING_FILE="${4:-}" bash "$repository_root/.github/scripts/check-maven-publication.sh"
)

check_version 1.2.3-SNAPSHOT 500 500
grep -Fx 'should_publish=true' "$test_root/output"
test ! -s "$test_root/requests"
check_version 1.2.3 404 404
grep -Fx 'should_publish=true' "$test_root/output"
grep -Fx 'https://repo.maven.apache.org/maven2/io/maryk/maryk-core-jvm/1.2.3/maryk-core-jvm-1.2.3.pom' "$test_root/requests"
check_version 1.2.3 200 200
grep -Fx 'should_publish=false' "$test_root/output"

for file in maryk-core-1.2.3.pom maryk-core-1.2.3.module maryk-core-jvm-1.2.3.pom maryk-core-jvm-1.2.3.module maryk-core-jvm-1.2.3.jar; do
  if check_version 1.2.3 200 200 "$file"; then
    echo "Accepted incomplete publication missing $file" >&2
    exit 1
  fi
  test ! -s "$test_root/output"
done

if check_version 1.2.3 200 404 || check_version 1.2.3 503 404 || check_version invalid 404 404; then
  echo 'Accepted incomplete publication, Central error or invalid version' >&2
  exit 1
fi
echo 'Maven Central publication eligibility tests passed'
