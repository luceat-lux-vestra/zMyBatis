#!/usr/bin/env bash
# Sourced only by the E2E candidate resolution step; caller owns set -euo pipefail.
# Build remains the independent authority at Merge Gate. Never use a locally built
# PR candidate or overwrite the producer's immutable artifact.
[[ "$EXPECTED_HEAD_SHA" =~ ^[0-9a-f]{40}$ ]]
test "$(git rev-parse HEAD)" = "$EXPECTED_HEAD_SHA"
name="zmybatis-validation-candidate-$EXPECTED_HEAD_SHA"
candidate_dir="$RUNNER_TEMP/zmybatis-validation-candidate"
mkdir "$candidate_dir"

lookup_candidate() {
  gh api --paginate "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/artifacts?per_page=100" |
    jq -sc --arg name "$name" '[.[].artifacts[] | select(.name == $name and .expired == false)]'
}

deadline=$((SECONDS + 600))
while :; do
  matches="$(lookup_candidate)"
  count="$(jq 'length' <<< "$matches")"
  test "$count" -le 1
  if [ "$count" -eq 1 ]; then break; fi
  jobs="$(gh api --paginate "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/attempts/$GITHUB_RUN_ATTEMPT/jobs?per_page=100" | jq -sc '[.[].jobs[] | select(.name == "Build")]')"
  if jq -e 'any(.[]; .status == "completed")' <<< "$jobs" >/dev/null; then
    echo "::error::Build completed without publishing its exact candidate"
    exit 1
  fi
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "::error::Timed out waiting for the exact Build artifact"
    exit 1
  fi
  sleep 5
done
candidate_artifact_id="$(jq -r '.[0].id' <<< "$matches")"
[[ "$candidate_artifact_id" =~ ^[1-9][0-9]*$ ]]
gh run download "$GITHUB_RUN_ID" \
  --repo "$GITHUB_REPOSITORY" --name "$name" --dir "$candidate_dir"
matches="$(lookup_candidate)"
test "$(jq 'length' <<< "$matches")" -eq 1
test "$(jq -r '.[0].id' <<< "$matches")" = "$candidate_artifact_id"
result="$(OBSERVED_CANDIDATE_ARTIFACT_ID="$candidate_artifact_id" \
  python3 .github/workflow-policy/verify_e2e_overlap_identity.py consume "$candidate_dir" "$java_target")"
artifact="$(jq -er '.archive' <<< "$result")"
candidate_sha="$(jq -er '.candidate_sha' <<< "$result")"
candidate_version="$(jq -er '.candidate_version' <<< "$result")"
candidate_artifact_name="$(jq -er '.candidate_artifact_name' <<< "$result")"
actual_sha256="$(jq -er '.plugin_sha256' <<< "$result")"
test "$candidate_artifact_id" = "$(jq -er '.candidate_artifact_id' <<< "$result")"
[[ "$artifact" != *$'\n'* && "$artifact" != *$'\r'* ]]
