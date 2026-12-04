#!/usr/bin/env bash
# Tests the trust policy of the plan roles that only the current CI can assume
# (BOXP-991 TD-02, plan A, stage P1). Expected values come from the spec (Obsidian
# Projects/arch-required-ci-migration/spec.md section 13, rules A3/A4, examples
# T1-T13), not from the implementation.
#
# The trust policy is evaluated by a simplified evaluator: one Allow statement, the
# action sts:AssumeRoleWithWebIdentity, the federated principal, and the operators
# StringEquals/StringLike over the OIDC claims (a missing claim fails the condition).
# It is not the real AWS evaluation.
# Usage: tests/plan-file-s3/test-plan-role-trust.sh [path/to/terraform/aws/tfaction]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
dir="${1:-${script_dir}/../../terraform/aws/tfaction}"
failures=0
fail() {
  echo "FAIL: $*"
  failures=$((failures + 1))
}

account=839695154978
provider="arn:aws:iam::${account}:oidc-provider/token.actions.githubusercontent.com"
trust_file="${dir}/policies/plan_role_v2_trust.json.tftpl"
roles_file="${dir}/plan_role_v2.tf"
for f in "$trust_file" "$roles_file"; do
  [[ -f "$f" ]] || {
    echo "FAIL: missing ${f}"
    exit 1
  }
done

# The template variables are fixed in plan_role_v2.tf (locals); read them from there
# so that the test checks the values that are applied.
local_value() {
  sed -n -E "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*\"([^\"]*)\"[[:space:]]*$/\1/p" "$roles_file" | head -n 1
}
repo="$(local_value plan_role_v2_repo)"
workflow="$(local_value plan_role_v2_workflow)"
[[ "$repo" == boxp/arch ]] || fail "A4 repo is '${repo}', want boxp/arch"
# A3: the identifier is a reusable workflow name that only post-switch definitions have.
[[ "$workflow" == .github/workflows/wc-plan-private.yaml ]] || fail "A3 workflow is '${workflow}', want .github/workflows/wc-plan-private.yaml"

trust="$(sed -e "s|\${oidc_provider_arn}|${provider}|g" -e "s|\${repo}|${repo}|g" -e "s|\${workflow}|${workflow}|g" "$trust_file")"
jq -e . >/dev/null <<<"$trust" || {
  echo "FAIL: the trust policy is not JSON after rendering"
  exit 1
}
if grep -qF "\${" <<<"$trust"; then
  fail "an unrendered template variable is left"
fi

# decide CLAIMS_JSON -> allow|deny
decide() {
  jq -r -n --argjson tp "$trust" --argjson claims "$1" --arg provider "$provider" '
    def arr: if type == "array" then . else [.] end;
    def glob($s): . as $p | ($p | gsub("(?<c>[.+^$(){}|\\[\\]\\\\])"; "\\\(.c)") | gsub("\\*"; ".*") | gsub("\\?"; ".")) as $re | $s | test("^" + $re + "$");
    def cond_ok:
      (.Condition // {}) | to_entries | all(
        .key as $op | .value | to_entries | all(
          .key as $k | (.value | arr) as $vals |
          if ($k | startswith("token.actions.githubusercontent.com:") | not) then error("unsupported condition key " + $k) else . end |
          ($claims[$k | ltrimstr("token.actions.githubusercontent.com:")]) as $actual |
          if $actual == null then false
          elif $op == "StringEquals" then ($vals | any(. == $actual))
          elif $op == "StringLike" then ($vals | any(glob($actual)))
          else error("unsupported condition operator " + $op) end));
    def applies:
      (.Action | arr | any(. == "sts:AssumeRoleWithWebIdentity")) and
      (.Principal.Federated | arr | any(. == $provider)) and cond_ok;
    ($tp.Statement | arr) as $s |
    if any($s[]; .Effect == "Deny" and applies) then "deny"
    elif any($s[]; .Effect == "Allow" and applies) then "allow"
    else "deny" end'
}

check() {
  local label="$1" claims="$2" want="$3" got
  got="$(decide "$claims")" || {
    fail "${label} evaluation error"
    return
  }
  if [[ "$got" == "$want" ]]; then
    echo "ok: ${label} -> ${got}"
  else
    fail "${label} expected ${want}, got ${got} (claims ${claims})"
  fi
}

claims() { # SUB JOB_WORKFLOW_REF [AUD]
  jq -cn --arg sub "$1" --arg jwr "$2" --arg aud "${3:-sts.amazonaws.com}" \
    '{aud: $aud, sub: $sub} + (if $jwr == "" then {} else {job_workflow_ref: $jwr} end)'
}

pr=repo:boxp/arch:pull_request
new_ref=boxp/arch/.github/workflows/wc-plan-private.yaml@refs/pull/16100/merge
check T1 "$(claims "$pr" "$new_ref")" allow
check T2 "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/heads/main)" deny
check T3 "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/16080/merge)" deny
check T4 "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/heads/boxp-978-old)" deny
check T5 "$(claims repo:boxp/arch:ref:refs/heads/x boxp/arch/.github/workflows/wc-plan-private.yaml@refs/heads/x)" deny
check T6 "$(claims repo:boxp/arch:ref:refs/heads/pull/1/merge boxp/arch/.github/workflows/wc-plan-private.yaml@refs/heads/pull/1/merge)" deny
check T7 "$(claims repo:boxp/arch:ref:refs/heads/main boxp/arch/.github/workflows/wc-plan-private.yaml@refs/heads/main)" deny
check T8 "$(claims repo:other/arch:pull_request other/arch/.github/workflows/wc-plan-private.yaml@refs/pull/1/merge)" deny
check T9 "$(claims "$pr" "$new_ref" https://github.com/boxp)" deny
check T10 "$(claims repo:boxp/arch:environment:prod "$new_ref")" deny
check T11 "$(claims "$pr" "")" deny
check T12 "$(claims "$pr" "$new_ref")" allow
check T13 "$(claims "$pr" boxp/arch/.github/workflows/wc-plan-private.yaml@refs/heads/main)" deny

# A4/A5: both new roles use this trust policy, and keep the permissions of the old roles.
role_block() {
  awk -v hdr="resource \"$1\" \"$2\" {" '
    index($0, hdr) == 1 { inside = 1; next }
    inside && /^}/ { exit }
    inside { print }
  ' "$roles_file"
}
for r in terraform_plan_v2 tfmigrate_plan_v2; do
  b="$(role_block aws_iam_role "$r")"
  if grep -Eq "^[[:space:]]*name[[:space:]]*=[[:space:]]*\"GitHubActions_Terraform_AWS_${r}\"" <<<"$b" &&
    grep -Eq '^[[:space:]]*assume_role_policy[[:space:]]*=[[:space:]]*local\.plan_role_v2_trust[[:space:]]*$' <<<"$b"; then
    echo "ok: A4 ${r} uses the restricted trust policy"
  else
    fail "A4 ${r} is missing or does not use local.plan_role_v2_trust"
  fi
done
if grep -Eq '^[[:space:]]*plan_role_v2_trust[[:space:]]*=[[:space:]]*templatefile\("\$\{path\.module\}/policies/plan_role_v2_trust\.json\.tftpl"' "$roles_file"; then
  echo "ok: A4 the trust policy is rendered from the tested template"
else
  fail "A4 local.plan_role_v2_trust is not rendered from policies/plan_role_v2_trust.json.tftpl"
fi
# A5: role -> policies (ReadOnlyAccess and the module policies by name).
want_attach() {
  local role="$1" policy="$2"
  if awk -v role="aws_iam_role.${role}.name" -v pol="$policy" '
      /^resource "aws_iam_role_policy_attachment"/ { inside = 1; r = 0; p = 0; next }
      inside && /^}/ { if (r && p) found = 1; inside = 0; next }
      inside && index($0, role) { r = 1 }
      inside && index($0, pol) { p = 1 }
      END { exit found ? 0 : 1 }' "$roles_file"; then
    echo "ok: A5 ${role} has ${policy}"
  else
    fail "A5 ${role} does not have ${policy}"
  fi
}
want_attach terraform_plan_v2 'arn:aws:iam::aws:policy/ReadOnlyAccess'
want_attach terraform_plan_v2 'GitHubActions_Terraform_AWS_read_terraform_state'
want_attach terraform_plan_v2 'GitHubActions_Terraform_AWS_lock_terraform_state'
want_attach tfmigrate_plan_v2 'arn:aws:iam::aws:policy/ReadOnlyAccess'
want_attach tfmigrate_plan_v2 'GitHubActions_Terraform_AWS_read_terraform_state'
want_attach tfmigrate_plan_v2 'GitHubActions_Terraform_AWS_read_tfmigrate_history'

if [[ "$failures" -ne 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all passed"
