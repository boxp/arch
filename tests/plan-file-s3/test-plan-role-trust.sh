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
# A5: role -> policies (ReadOnlyAccess and the module policies by name), as the exact set of
# attachments, read from the role and policy_arn values (not from comments). Module policies
# have no ARN output, so each of those attachments must depend on module.aws.
# shellcheck disable=SC2016 # matches the literal ${...} in the Terraform code
attachments() {
  awk '
    /^resource "aws_iam_role_policy_attachment"/ { inside = 1; r = ""; p = ""; d = 0; next }
    inside && /^}/ { print r "|" p "|" d; inside = 0; next }
    inside && /^[[:space:]]*role[[:space:]]*=/ { sub(/^[^=]*=[[:space:]]*/, ""); r = $0 }
    inside && /^[[:space:]]*policy_arn[[:space:]]*=/ { sub(/^[^=]*=[[:space:]]*/, ""); gsub(/"/, ""); p = $0 }
    inside && /^[[:space:]]*depends_on[[:space:]]*=[[:space:]]*\[module\.aws\][[:space:]]*$/ { d = 1 }
  ' "$roles_file" | sed -e 's/^aws_iam_role\.\([a-z0-9_]*\)\.name|/\1|/' \
    -e 's/arn:aws:iam::\${local\.plan_role_v2_account}:policy\//module:/' | sort
}
want_attachments="$(
  sort <<'WANT'
terraform_plan_v2|arn:aws:iam::aws:policy/ReadOnlyAccess|0
terraform_plan_v2|module:GitHubActions_Terraform_AWS_read_terraform_state|1
terraform_plan_v2|module:GitHubActions_Terraform_AWS_lock_terraform_state|1
tfmigrate_plan_v2|arn:aws:iam::aws:policy/ReadOnlyAccess|0
tfmigrate_plan_v2|module:GitHubActions_Terraform_AWS_read_terraform_state|1
tfmigrate_plan_v2|module:GitHubActions_Terraform_AWS_read_tfmigrate_history|1
WANT
)"
got_attachments="$(attachments)"
if [[ "$got_attachments" == "$want_attachments" ]]; then
  echo "ok: A5 the new roles have exactly the old roles' policies (module policies after module.aws)"
else
  fail "A5 attachments differ: $(diff <(echo "$want_attachments") <(echo "$got_attachments") | grep '^[<>]' | tr '\n' ' ')"
fi


# BOXP-991 TD-07 (spec section 13.2, stage P3, rules C1/C2, examples O1-O9): the old plan
# roles of the module trust only main. The conditions are read from the file iam.tf passes
# to the module (assume_role_policy_pr_conditions), and the module builds one Allow
# statement for the OIDC provider from them.
old_conditions_file="${dir}/policies/plan_role_old_trust_conditions.json"
iam_file="${dir}/iam.tf"
if [[ -f "$old_conditions_file" ]] && jq -e 'type == "array" and length > 0' "$old_conditions_file" >/dev/null 2>&1; then
  trust="$(jq -c --arg provider "$provider" '{Version: "2012-10-17", Statement: [{
      Effect: "Allow", Action: "sts:AssumeRoleWithWebIdentity",
      Principal: {Federated: $provider},
      Condition: (group_by(.test) | map({key: .[0].test, value: (map({key: .variable, value: .values}) | from_entries)}) | from_entries)}]}' "$old_conditions_file")"
  main=repo:boxp/arch:ref:refs/heads/main
  check O1 "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/heads/main)" deny
  check O1b "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/16080/merge)" deny
  check O1c "$(claims "$pr" boxp/arch/.github/workflows/wc-plan.yaml@refs/heads/boxp-978-old)" deny
  check O1d "$(claims "$pr" "$new_ref")" deny
  check O2 "$(claims "$main" boxp/arch/.github/workflows/tailscale-wif-plan.yaml@refs/heads/main)" allow
  check O4 "$(claims repo:boxp/arch:ref:refs/heads/x boxp/arch/.github/workflows/x.yaml@refs/heads/x)" deny
  check O5 "$(claims repo:boxp/arch:ref:refs/heads/main-x boxp/arch/.github/workflows/x.yaml@refs/heads/main-x)" deny
  check O6 "$(claims repo:other/arch:ref:refs/heads/main other/arch/.github/workflows/x.yaml@refs/heads/main)" deny
  check O7 "$(claims "$main" boxp/arch/.github/workflows/tailscale-wif-plan.yaml@refs/heads/main https://github.com/boxp)" deny
  check O8 "$(claims repo:boxp/arch:environment:prod boxp/arch/.github/workflows/x.yaml@refs/heads/main)" deny
  check O9 "$(jq -cn '{aud: "sts.amazonaws.com", job_workflow_ref: "boxp/arch/.github/workflows/x.yaml@refs/heads/main"}')" deny
else
  fail "C1 missing or empty ${old_conditions_file}"
fi
# C1: iam.tf passes exactly that file to the module (not the module default repo:boxp/arch:*).
# shellcheck disable=SC2016 # matches the literal ${path.module} in the Terraform code
if grep -Eq '^[[:space:]]*assume_role_policy_pr_conditions[[:space:]]*=[[:space:]]*jsondecode\(file\("\$\{path\.module\}/policies/plan_role_old_trust_conditions\.json"\)\)[[:space:]]*$' "$iam_file"; then
  echo "ok: C1 the module uses the tested conditions for the old plan roles"
else
  fail "C1 iam.tf does not set assume_role_policy_pr_conditions from policies/plan_role_old_trust_conditions.json"
fi

if [[ "$failures" -ne 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all passed"
