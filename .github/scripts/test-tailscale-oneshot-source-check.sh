#!/usr/bin/env bash
# Tests for tailscale-oneshot-source-check.sh (BOXP-937, stage 3 PR-A, rule R0).
# The expected values come from the spec examples S1-S19
# (Obsidian: Projects/arch-required-ci-migration/spec.md section 7), not from the script.
# The "before" files are the current wif.tf / outputs.tf of this checkout.
# Usage: .github/scripts/test-tailscale-oneshot-source-check.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "${script_dir}/../.." && pwd)"
check="${script_dir}/tailscale-oneshot-source-check.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

tf_dir='terraform/tailscale/lolice'
failures=0

identity() {
  # identity [EXTRA_CLAIM_LINES] [SUBJECT] [SCOPE_FIRST] [DESCRIPTION] [INNER_EXTRA]
  local extra="${1:-}" subject="${2:-repo:boxp/arch:pull_request}" first="${3:-policy_file:read}"
  local desc="${4:-GitHub Actions arch plan read only (pull_request)}" inner="${5:-}"
  cat <<EOF

# Read only identity for pull_request plans (BOXP-937 PR-B).
resource "tailscale_federated_identity" "github_actions_arch_ci_plan_pr" {
  description = "${desc}"
  issuer      = "https://token.actions.githubusercontent.com"
  subject     = "${subject}"

  scopes = [
    "${first}",
    "devices:core:read",
    "devices:posture_attributes:read",
    "auth_keys:read",
    "federated_keys:read",
  ]
  tags = ["tag:subnet-router"]

  custom_claim_rules = {
    repository = "boxp/arch"
    event_name = "pull_request"
    base_ref   = "main"
${extra}  }
${inner}
  depends_on = [tailscale_acl.this]
}
EOF
}

output_block() {
  local value="${1:-tailscale_federated_identity.github_actions_arch_ci_plan_pr.id}" extra="${2:-}"
  cat <<EOF

output "arch_ci_plan_pr_wif_client_id" {
  description = "Non-secret client ID for TAILSCALE_WIF_CI_PLAN_CLIENT_ID."
  value       = ${value}
${extra}}
EOF
}

# new_repo NAME: a git repo whose first commit (before) has the current files.
new_repo() {
  local r="${work}/$1"
  mkdir -p "${r}/${tf_dir}" "${r}/.github/workflows"
  cp "${repo_root}/${tf_dir}/wif.tf" "${repo_root}/${tf_dir}/outputs.tf" "${repo_root}/${tf_dir}/acl.tf" "${r}/${tf_dir}/"
  echo 'name: apply' >"${r}/.github/workflows/apply.yaml"
  git -C "$r" init -q
  git -C "$r" -c user.name=t -c user.email=t@example.invalid add -A
  git -C "$r" -c user.name=t -c user.email=t@example.invalid commit -q -m before
  echo "$r"
}

commit() {
  git -C "$1" -c user.name=t -c user.email=t@example.invalid add -A
  git -C "$1" -c user.name=t -c user.email=t@example.invalid commit -q -m after
}

# run_case ID EXPECTED(ok|reject) REPO [BEFORE]
run_case() {
  local id="$1" expected="$2" r="$3" before="${4:-}" status=0
  if [ -z "$before" ]; then
    before="$(git -C "$r" rev-parse HEAD~1)"
  fi
  REPO_DIR="$r" BEFORE="$before" AFTER="$(git -C "$r" rev-parse HEAD)" "$check" >"${work}/${id}.out" 2>&1 || status=$?
  local actual=reject
  if [ "$status" -eq 0 ]; then actual=ok; fi
  if [ "$actual" = "$expected" ]; then
    echo "ok   ${id}: ${actual}"
  else
    echo "FAIL ${id}: expected ${expected}, got ${actual} (exit ${status})"
    sed 's/^/     /' "${work}/${id}.out"
    failures=$((failures + 1))
  fi
}

# append REPO IDENTITY_TEXT OUTPUT_TEXT
append() {
  printf '%s\n' "$2" >>"$1/${tf_dir}/wif.tf"
  printf '%s\n' "$3" >>"$1/${tf_dir}/outputs.tf"
}

optional_claims='    workflow_ref     = "boxp/arch/.github/workflows/test.yaml@refs/pull/*/merge"
    job_workflow_ref = "boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/*/merge"
'

r="$(new_repo s1)"
append "$r" "$(identity)" "$(output_block)"
commit "$r"
run_case S1 ok "$r"
r="$(new_repo s2)"
append "$r" "$(identity "$optional_claims")" "$(output_block)"
commit "$r"
run_case S2 ok "$r"

r="$(new_repo s3)"
append "$r" "$(identity | sed -e 's/  issuer      =/  issuer =/' -e 's/^  tags/\t\ttags/')
// trailing comment line

# another" "$(output_block)"
commit "$r"
run_case S3 ok "$r"

r="$(new_repo s4)"
append "$r" "$(identity)" "$(output_block)"
mkdir -p "$r/docs/project_docs/BOXP-937"
echo note >"$r/docs/project_docs/BOXP-937/x.md"
commit "$r"
run_case S4 ok "$r"

r="$(new_repo s5)"
append "$r" "$(identity)" "$(output_block 'substr(tailscale_federated_identity.github_actions_arch_ci_plan_pr.id, 0, 4)')"
commit "$r"
run_case S5 reject "$r"

r="$(new_repo s6)"
append "$r" "$(identity)" "$(output_block '' '  sensitive   = false
')"
commit "$r"
run_case S6 reject "$r"

r="$(new_repo s7)"
append "$r" "$(identity)
ephemeral \"random_password\" \"x\" { length = 8 }" "$(output_block)"
commit "$r"
run_case S7 reject "$r"

r="$(new_repo s8)"
append "$r" "$(identity)" "$(output_block)"
echo '# changed' >>"$r/${tf_dir}/acl.tf"
commit "$r"
run_case S8 reject "$r"

r="$(new_repo s9)"
append "$r" "$(identity)" "$(output_block)"
echo '# changed' >>"$r/.github/workflows/apply.yaml"
commit "$r"
run_case S9 reject "$r"

r="$(new_repo s10)"
block="$(identity)"
awk -v block="$block" '/^# Production tfaction plan\/tfmigrate plan on PRs/ { print block; print "" } { print }' \
  "$r/${tf_dir}/wif.tf" >"$r/wif.tmp" && mv "$r/wif.tmp" "$r/${tf_dir}/wif.tf"
printf '%s\n' "$(output_block)" >>"$r/${tf_dir}/outputs.tf"
commit "$r"
run_case S10 reject "$r"

# S11 edits a line that already exists in "before". The line is a fixed fixture
# committed here, so the case does not depend on the current wif.tf (PR-D removes
# the old identity, and its subject line with it).
r="$(new_repo s11)"
printf '%s\n' '' 'locals {' '  s11_existing_subject = "repo:boxp/arch:*"' '}' >>"$r/${tf_dir}/wif.tf"
commit "$r"
sed -i 's|s11_existing_subject = "repo:boxp/arch:\*"|s11_existing_subject = "repo:boxp/*"|' "$r/${tf_dir}/wif.tf"
if git -C "$r" diff --quiet; then
  echo "FAIL S11: the fixture edit changed nothing"
  failures=$((failures + 1))
fi
append "$r" "$(identity)" "$(output_block)"
commit "$r"
run_case S11 reject "$r"

r="$(new_repo s12)"
append "$r" "$(identity '' 'repo:boxp/arch:*')" "$(output_block)"
commit "$r"
run_case S12 reject "$r"
r="$(new_repo s13)"
append "$r" "$(identity '' '' 'auth_keys')" "$(output_block)"
commit "$r"
run_case S13 reject "$r"

# shellcheck disable=SC2016 # the ${} is the HCL text under test
interpolated='x ${var.github_repository}'
r="$(new_repo s14)"
append "$r" "$(identity '' '' '' "$interpolated")" "$(output_block)"
commit "$r"
run_case S14 reject "$r"

r="$(new_repo s15)"
append "$r" "$(identity '' '' '' '' '  provisioner "local-exec" {
    command = "true"
  }')" "$(output_block)"
commit "$r"
run_case S15 reject "$r"

r="$(new_repo s16)"
printf '%s\n' "$(identity)" >>"$r/${tf_dir}/wif.tf"
commit "$r"
run_case S16 reject "$r"

r="$(new_repo s17)"
append "$r" "$(identity)" "$(output_block)"
commit "$r"
run_case S17 reject "$r" 0000000000000000000000000000000000000000

r="$(new_repo s18)"
append "$r" "$(identity)" "$(output_block)"
commit "$r"
main_branch="$(git -C "$r" symbolic-ref --short HEAD)"
git -C "$r" checkout -q --orphan other && git -C "$r" -c user.name=t -c user.email=t@example.invalid commit -q -m other
unrelated="$(git -C "$r" rev-parse HEAD)"
git -C "$r" checkout -q "$main_branch"
run_case S18 reject "$r" "$unrelated"

r="$(new_repo s19)"
append "$r" "$(identity | sed 's|^  tags = \["tag:subnet-router"\]$|  tags = ["tag:subnet-router"] # comment|')" "$(output_block)"
commit "$r"
run_case S19 reject "$r"

if [ "$failures" -ne 0 ]; then
  echo "${failures} case(s) failed"
  exit 1
fi
echo "all cases passed"
