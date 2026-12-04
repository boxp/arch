#!/usr/bin/env bash
# Cancel a PR test run that may use a pre-switch workflow definition, and report
# (without deleting) plan json/binary artifacts such a run uploaded.
# Runs from the default branch via workflow_run. Spec: arch-required-ci spec
# section 12 (BOXP-991 / INC-10 AI-2).
#
# Env: GITHUB_EVENT_PATH, GITHUB_REPOSITORY, GH_TOKEN (actions:write).
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
ev=${GITHUB_EVENT_PATH:?}
repo=${GITHUB_REPOSITORY:?}

field() { jq -r "$1 // empty" "$ev"; }

action=$(field '.action')
run_id=$(field '.workflow_run.id')
event=$(field '.workflow_run.event')
created_at=$(field '.workflow_run.created_at')
started_at=$(field '.workflow_run.run_started_at')
head_sha=$(field '.workflow_run.head_sha')
attempt=$(field '.workflow_run.run_attempt')
name=$(field '.workflow_run.name')

echo "run=${run_id} name=${name} event=${event} action=${action} attempt=${attempt} created_at=${created_at} run_started_at=${started_at}"

case "$event" in
  pull_request | pull_request_target) ;;
  *)
    echo "allow (not a pull request run)"
    exit 0
    ;;
esac

bases=$(jq -r '.workflow_run.pull_requests[]?.base.ref' "$ev")
if [[ -z "$bases" && -n "$head_sha" ]]; then
  # The payload omits pull_requests for some runs; look them up by head SHA.
  bases=$(gh api "repos/${repo}/commits/${head_sha}/pulls" \
    --jq ".[] | select(.head.sha == \"${head_sha}\") | .base.ref" 2>/dev/null || true)
fi
echo "base refs: $(tr '\n' ' ' <<<"${bases:-<unknown>}")"

decision=$(CREATED_AT="$created_at" BASE_REFS="$bases" "${here}/decide.sh")
echo "decision: ${decision}"
if [[ "$decision" == "allow" ]]; then
  exit 0
fi

case "$action" in
  requested | in_progress)
    if gh api -X POST "repos/${repo}/actions/runs/${run_id}/cancel" >/dev/null; then
      echo "::warning::Cancelled run ${run_id} (${decision}). Do not re-run it; push a new commit to a PR based on main instead."
    else
      echo "::warning::Cancel request for run ${run_id} was refused (probably already finished); the completed check reports any uploaded plan artifacts."
    fi
    ;;
  completed)
    # Only artifacts of this attempt: earlier attempts' artifacts are the known
    # existing exposure (deletion is an owner decision, not done here).
    found=$(gh api --paginate "repos/${repo}/actions/runs/${run_id}/artifacts?per_page=100" \
      --jq ".artifacts[] | select((.name | startswith(\"terraform_plan_json_\") or startswith(\"terraform_plan_file_\")) and .created_at >= \"${started_at}\") | \"\(.id)\t\(.name)\"")
    if [[ -n "$found" ]]; then
      echo "::error::Run ${run_id} (${decision}) uploaded plan artifacts to public Artifacts. Not deleted (owner decision). IDs and names only:"
      echo "$found"
      exit 1
    fi
    echo "no plan json/binary artifacts uploaded by this attempt"
    ;;
  *)
    echo "unknown action '${action}'" >&2
    exit 1
    ;;
esac
