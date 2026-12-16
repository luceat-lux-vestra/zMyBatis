#!/usr/bin/env bash
# Sourced only by the E2E candidate resolution step; caller owns set -euo pipefail.
# Build remains the independent authority at Merge Gate. Never use a locally built
# PR candidate or overwrite the producer's immutable artifact.
[[ "$EXPECTED_HEAD_SHA" =~ ^[0-9a-f]{40}$ ]]
test "$(git rev-parse HEAD)" = "$EXPECTED_HEAD_SHA"
name="zmybatis-validation-candidate-$EXPECTED_HEAD_SHA"
policy_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../workflow-policy" && pwd -P)"
candidate_dir="$RUNNER_TEMP/zmybatis-validation-candidate"
mkdir "$candidate_dir"

# A shorter explicit budget is useful for deterministic regression controls.
# Canonical workflows always pass 600; no environment-controlled extension.
budget="${1:-600}"
[[ "$budget" =~ ^[1-9][0-9]{0,2}$ ]]
test "$budget" -le 600
deadline=$((SECONDS + budget))
bounded_gh() {
  local remaining=$((deadline - SECONDS))
  if [ "$remaining" -le 0 ]; then
    echo "::error::Timed out waiting for the exact Build artifact" >&2
    return 1
  fi
  if ! timeout --signal=KILL "${remaining}s" gh "$@"; then
    echo "::error::Candidate rendezvous GitHub request failed or timed out" >&2
    return 1
  fi
}

lookup_candidate() {
  bounded_gh api --paginate "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/artifacts?per_page=100" |
    jq -sc --arg name "$name" '[.[].artifacts[] | select(.name == $name and .expired == false)]'
}

while :; do
  matches="$(lookup_candidate)"
  count="$(jq 'length' <<< "$matches")"
  test "$count" -le 1
  if [ "$count" -eq 1 ]; then break; fi
  jobs="$(bounded_gh api --paginate "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/attempts/$GITHUB_RUN_ATTEMPT/jobs?per_page=100" | jq -sc '[.[].jobs[] | select(.name == "Build" or .name == "Full qualification / Build")]')"
  if jq -e 'any(.[]; .status == "completed")' <<< "$jobs" >/dev/null; then
    # The upload can become visible between the artifact and job-status calls.
    matches="$(lookup_candidate)"
    count="$(jq 'length' <<< "$matches")"
    test "$count" -le 1
    if [ "$count" -eq 1 ]; then break; fi
    if jq -e 'any(.[]; .status == "completed" and .conclusion != "success")' <<< "$jobs" >/dev/null; then
      echo "::error::Build failed without publishing its exact candidate"
      exit 1
    fi
    # A successful Build can precede artifact-list consistency. Keep polling.
  fi
  # An absent current-attempt Build can mean either a lane-only retry or a
  # not-yet-scheduled Build. Do not reject the latter based on an older attempt.
  remaining=$((deadline - SECONDS))
  if [ "$remaining" -le 0 ]; then
    echo "::error::Timed out waiting for the exact Build artifact"
    exit 1
  fi
  if [ "$remaining" -lt 5 ]; then sleep "$remaining"; else sleep 5; fi
done
candidate_artifact_id="$(jq -r '.[0].id' <<< "$matches")"
[[ "$candidate_artifact_id" =~ ^[1-9][0-9]*$ ]]
bounded_gh run download "$GITHUB_RUN_ID" \
  --repo "$GITHUB_REPOSITORY" --name "$name" --dir "$candidate_dir"
matches="$(lookup_candidate)"
test "$(jq 'length' <<< "$matches")" -eq 1
test "$(jq -r '.[0].id' <<< "$matches")" = "$candidate_artifact_id"
result="$(OBSERVED_CANDIDATE_ARTIFACT_ID="$candidate_artifact_id" \
  python3 "$policy_root/verify_e2e_overlap_identity.py" consume "$candidate_dir" "$java_target")"
artifact="$(jq -er '.archive' <<< "$result")"
candidate_sha="$(jq -er '.candidate_sha' <<< "$result")"
candidate_version="$(jq -er '.candidate_version' <<< "$result")"
candidate_artifact_name="$(jq -er '.candidate_artifact_name' <<< "$result")"
actual_sha256="$(jq -er '.plugin_sha256' <<< "$result")"
test "$candidate_artifact_id" = "$(jq -er '.candidate_artifact_id' <<< "$result")"
[[ "$artifact" != *$'\n'* && "$artifact" != *$'\r'* ]]
