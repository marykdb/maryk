#!/usr/bin/env bash
set -euo pipefail

publish_workflow=.github/workflows/publish.yml
release_workflow=.github/workflows/release-installers.yml
app_build=app/build.gradle.kts
build_verifier=.github/scripts/verify-build-provenance.sh

check_required() {
  local workflow=$1
  shift
  for fragment in "$@"; do
    if ! grep -Fq -- "$fragment" "$workflow"; then
      echo "$workflow is missing required fragment: $fragment" >&2
      exit 1
    fi
  done
}

check_required "$build_verifier" \
  'git merge-base --is-ancestor "$actual_sha" origin/main' \
  'actions/workflows/build.yml/runs?branch=main&event=push&status=completed&head_sha=$actual_sha' \
  'select(.conclusion == "success")' \
  ': "${GH_TOKEN:?GH_TOKEN must be set}"' \
  'MARYK_BUILD_RUN_ID'

check_required "$publish_workflow" \
  'group: "${{ github.workflow }}-maven-central-io.maryk"' \
  'github.event.workflow_run.head_sha' \
  'github.event.workflow_run.event == '\''push'\''' \
  'github.event.workflow_run.repository.full_name == github.repository' \
  'github.event.workflow_run.head_repository.full_name == github.repository' \
  'github.event.workflow_run.head_branch == github.event.repository.default_branch' \
  'ref: ${{ env.EXPECTED_REF }}' \
  'EXPECTED_SHA="$EXPECTED_REF" bash .github/scripts/verify-build-provenance.sh' \
  'BUILD_RUN_ID: ${{ github.event_name == '\''workflow_run'\'' && github.event.workflow_run.id || '\'''\'' }}' \
  'actions: read' \
  'GH_TOKEN: ${{ github.token }}' \
  'id: provenance' \
  'needs: prepare' \
  'if: needs.prepare.outputs.should_publish == '\''true'\''' \
  'ref: ${{ env.MARYK_BUILD_SHA }}' \
  'MARYK_BUILD_SHA: ${{ needs.prepare.outputs.sha }}' \
  'MARYK_BUILD_RUN_ID: ${{ needs.prepare.outputs.build_run_id }}' \
  'name: Record publish provenance' \
  'MARYK_PUBLISH_SHA=$MARYK_BUILD_SHA' \
  'env.MARYK_PUBLISH_SHA !=' \
  'build_run_id=$MARYK_BUILD_RUN_ID'

check_required "$publish_workflow" \
  'name: Download tested native comparators' \
  'pattern: publish-gradle-task-cache-v1-*' \
  'pattern: prepared-maven-v1-*' \
  '$(cat "$shard/source-sha") != "$MARYK_BUILD_SHA"' \
  'publication=(publishPreparedMarykMaven "-Pmaryk.preparedMavenDirectory=$prepared")' \
  'run-id: ${{ env.MARYK_BUILD_RUN_ID }}' \
  'repository: ${{ github.repository }}' \
  'pattern: rocksdb-jvm-native-*' \
  '-Pmaryk.rocksdbNativeArtifactsDir=$PWD/rocksdb-native-resources'

check_required .github/workflows/build.yml \
  'native-jvm-comparator:' \
  'MARYK_REQUIRE_NATIVE_COMPARATOR:' \
  'uses: ./.github/actions/upload-publish-gradle-cache' \
  'uses: ./.github/actions/stage-maven-publications' \
  'name: rocksdb-jvm-native-${{ matrix.platform }}'

check_required .github/actions/upload-publish-gradle-cache/action.yml \
  'name: publish-gradle-task-cache-v1-${{ runner.arch }}-${{ inputs.shard }}'

check_required .github/actions/stage-maven-publications/action.yml \
  'name: prepared-maven-v1-${{ inputs.shard }}' \
  'printf '\''%s\n'\'' "$GITHUB_SHA" > "$stage/source-sha"'

check_required "$release_workflow" \
  'types: [published]' \
  'description: Existing release tag to build and attach' \
  'os: macos-15' \
  'ref: ${{ env.RELEASE_TAG }}' \
  'actions: read' \
  'is_draft=$(gh release view "$TAG" --json isDraft --jq '\''.isDraft'\'')' \
  'if [[ "$is_draft" != "false" ]]; then' \
  'WORKFLOW_SHA: ${{ github.sha }}' \
  "if: github.event_name == 'workflow_dispatch'" \
  'git show "$WORKFLOW_SHA:gradle/verification-metadata.xml" > gradle/verification-metadata.xml' \
  'git show "$WORKFLOW_SHA:cli/scripts/verify-native-bundle.sh" > cli/scripts/verify-native-bundle.sh' \
  'EXPECTED_SHA="$ACTUAL_SHA" bash .github/scripts/verify-build-provenance.sh' \
  'name: Verify matching Maven publication' \
  'SOURCE_SHA: ${{ steps.provenance.outputs.source_sha }}' \
  'maven_published_locally:' \
  'default: false' \
  'MAVEN_PUBLISHED_LOCALLY: ${{ inputs.maven_published_locally || false }}' \
  'git show "$WORKFLOW_SHA:.github/scripts/verify-installer-publication.sh" > .github/scripts/verify-installer-publication.sh' \
  'bash .github/scripts/verify-installer-publication.sh' \
  ':app:verifyDistributionVersion' \
  '-PreleaseTag="$RELEASE_TAG"' \
  'Smoke test packaged macOS app' \
  'hdiutil attach "$dmg"' \
  'Smoke test packaged Linux app' \
  'sudo install -d -m 0755 /usr/share/desktop-directories' \
  'sudo dpkg --install "$deb"' \
  'Smoke test packaged Windows app' \
  'Start-Process msiexec.exe' \
  'actions/download-artifact@3e5f45b2cfb9172054b4087a40e8e0b5a5461e7c' \
  "! -name 'SHA256SUMS'" \
  'Duplicate release asset basename:'

check_required "$app_build" 'check(tag == releaseVersion)'

if grep -Fq -- "select(.isDraft" "$release_workflow"; then
  echo "Manual installer releases must assert the explicit false draft value" >&2
  exit 1
fi

if grep -Fq -- 'check(tag == "v$releaseVersion")' "$app_build"; then
  echo "Installer release verification must use bare version tags" >&2
  exit 1
fi

if grep -Fq 'workflow_run:' "$release_workflow"; then
  echo "Installer releases must not run for every successful build" >&2
  exit 1
fi

echo "Publish and release-installer workflow structures are valid"
