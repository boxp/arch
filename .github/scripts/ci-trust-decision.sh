#!/usr/bin/env bash
# BOXP-937: decide whether the privileged jobs of test.yaml (pull_request) may run.
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md (section 2).
#
# Inputs (environment, each exactly "true" or "false"):
#   SAME_REPO      the PR head is a branch of this repository (not a fork)
#   CI_DEFINITION  the PR changes a CI definition (.github/workflows/**, .github/scripts/**,
#                  .github/actions/**, tfaction-root.yaml, aqua/aqua-policy.yaml, aqua/registry.yaml)
#   TERRAFORM      the PR changes terraform/** (a plan is needed)
#   RENOVATE       the PR author is renovate[bot]
#   BASE_MAIN      the PR base branch is main (BOXP-978 R27: the plan settings come from the
#                  base side of the merge commit, so only PRs into main get the privileged plan)
# Outputs ($GITHUB_OUTPUT):
#   privileged=true|false       secrets / write tokens / OIDC may be used
#   guard=pass|fail             fail: the PR needs a plan that cannot run without privilege
#   guard_message=...           why the guard failed (empty on pass)
#   auto_merge_hold=true|false  a Renovate PR whose auto-merge judgement cannot run
# Any other input value is rejected with a non-zero exit (fail closed).
set -euo pipefail

check_bool() {
  local name="$1" value="${!1-}"
  if [[ "$value" != true && "$value" != false ]]; then
    echo "::error::ci-trust-decision: ${name} must be true or false, got '${value}'" >&2
    exit 2
  fi
}

for v in SAME_REPO CI_DEFINITION TERRAFORM RENOVATE BASE_MAIN; do
  check_bool "$v"
done
: "${GITHUB_OUTPUT:?GITHUB_OUTPUT is required}"

privileged=false
if [[ "$SAME_REPO" == true && "$CI_DEFINITION" == false && "$BASE_MAIN" == true ]]; then
  privileged=true
fi

guard=pass
message=""
if [[ "$privileged" == false && "$TERRAFORM" == true ]]; then
  guard=fail
  if [[ "$SAME_REPO" == false ]]; then
    message="This PR changes terraform/** from a fork. The plan needs credentials that fork PRs do not get. Open the PR again from a branch of the same repository."
  elif [[ "$CI_DEFINITION" == true ]]; then
    message="This PR changes both a CI definition and terraform/**. The plan does not run when the CI definition changes (it would run the changed definition with credentials). Please split the PR: merge the CI definition change first."
  else
    message="This PR changes terraform/** but its base branch is not main. The privileged plan runs only for PRs into main (a different base can carry plan settings that publish plan files). Open the PR again with main as the base."
  fi
fi

hold=false
if [[ "$RENOVATE" == true && "$privileged" == false ]]; then
  hold=true
fi

{
  echo "privileged=${privileged}"
  echo "guard=${guard}"
  echo "guard_message=${message}"
  echo "auto_merge_hold=${hold}"
} >>"$GITHUB_OUTPUT"

echo "same_repo=${SAME_REPO} ci_definition=${CI_DEFINITION} terraform=${TERRAFORM} renovate=${RENOVATE} base_main=${BASE_MAIN}"
echo "privileged=${privileged} guard=${guard} auto_merge_hold=${hold}"
