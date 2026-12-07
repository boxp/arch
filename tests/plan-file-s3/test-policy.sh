#!/usr/bin/env bash
# Tests the private S3 store of Terraform plan files (BOXP-978 TD-02).
# Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 10, rules R16-R20 and R23, examples Q1-Q14; section 13/13.2, Q15-Q17 and O3),
# not from the implementation.
#
# The policies are evaluated by a simplified evaluator: same account, an explicit
# Deny wins, an Allow comes from the identity policies of the role (modelled below)
# or the bucket policy, and only the condition keys aws:PrincipalArn and
# aws:SecureTransport are supported. It is not the real AWS evaluation.
# Usage: tests/plan-file-s3/test-policy.sh [path/to/terraform/aws/tfaction]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
dir="${1:-${script_dir}/../../terraform/aws/tfaction}"
failures=0
fail() {
  echo "FAIL: $*"
  failures=$((failures + 1))
}

bucket=boxp-arch-tfaction-plan-file
account=839695154978
plan_role="arn:aws:iam::${account}:role/GitHubActions_Terraform_AWS_terraform_plan"
apply_role="arn:aws:iam::${account}:role/GitHubActions_Terraform_AWS_terraform_apply"
tfmigrate_plan_role="arn:aws:iam::${account}:role/GitHubActions_Terraform_AWS_tfmigrate_plan"
# BOXP-991 TD-02 (spec section 13, A5, stage P1): the plan roles only the current CI can assume.
plan_role_v2="arn:aws:iam::${account}:role/GitHubActions_Terraform_AWS_terraform_plan_v2"
tfmigrate_plan_role_v2="arn:aws:iam::${account}:role/GitHubActions_Terraform_AWS_tfmigrate_plan_v2"
# BOXP-1114 (CD-04, plan A): the apply role of the GitHub settings targets.
github_apply_role="arn:aws:iam::${account}:role/GitHubActions_Terraform_GitHub_terraform_apply"

# The writers of plan files come from the Terraform code (plan_file_s3.tf, plan_role_arns),
# not from a fixed list, so dropping a role there fails Q5/Q15 (BOXP-991 review).
tf_role_arn() {
  case "$1" in
    module.aws.aws_iam_role_terraform_plan_arn) echo "$plan_role" ;;
    aws_iam_role.terraform_plan_v2.arn) echo "$plan_role_v2" ;;
    module.aws.aws_iam_role_tfmigrate_plan_arn) echo "$tfmigrate_plan_role" ;;
    aws_iam_role.tfmigrate_plan_v2.arn) echo "$tfmigrate_plan_role_v2" ;;
    module.aws.aws_iam_role_terraform_apply_arn) echo "$apply_role" ;;
    aws_iam_role.github_terraform_apply.arn) echo "$github_apply_role" ;;
    *) echo "unknown:$1" ;;
  esac
}
plan_writer_arns="$(
  awk '
    /^[[:space:]]*plan_role_arns[[:space:]]*=[[:space:]]*\[/ { inside = 1; next }
    inside && /^[[:space:]]*\]/ { exit }
    inside { sub(/#.*/, ""); gsub(/[[:space:],]/, ""); if ($0 != "") print }
  ' "${dir}/plan_file_s3.tf" | while read -r expr; do tf_role_arn "$expr"; done | jq -R . | jq -cs .
)"
# The readers of plan files (plan_file_s3.tf, apply_role_arns), from the code as above.
plan_reader_arns="$(
  awk '
    /^[[:space:]]*apply_role_arns[[:space:]]*=[[:space:]]*\[/ { inside = 1; next }
    inside && /^[[:space:]]*\]/ { exit }
    inside { sub(/#.*/, ""); gsub(/[[:space:],]/, ""); if ($0 != "") print }
  ' "${dir}/plan_file_s3.tf" | while read -r expr; do tf_role_arn "$expr"; done | jq -R . | jq -cs .
)"
# The roles that have the put policy attached (aws_iam_role_policy with the put template).
put_policy_roles="$(
  awk '
    /^resource "aws_iam_role_policy" / { inside = 1; r = ""; t = 0; next }
    inside && /^}/ { if (t) print r; inside = 0; next }
    inside && /^[[:space:]]*role[[:space:]]*=/ { sub(/^[^=]*=[[:space:]]*/, ""); r = $0 }
    inside && /plan_file_put_policy\.json\.tftpl/ { t = 1 }
  ' "${dir}"/*.tf | sed -e 's/^aws_iam_role\.\([a-z0-9_]*\)\.name$/aws_iam_role.\1.arn/' \
    -e 's/^module\.aws\.aws_iam_role_\([a-z_]*\)_name$/module.aws.aws_iam_role_\1_arn/' |
    while read -r expr; do tf_role_arn "$expr"; done
)"
has_put_policy() { grep -qxF "$1" <<<"$put_policy_roles"; }

render() {
  sed -e "s|\${bucket}|${bucket}|g" \
    -e "s|\${jsonencode(apply_role_arns)}|${plan_reader_arns}|g" \
    -e "s|\${jsonencode(plan_role_arns)}|${plan_writer_arns}|g" \
    -e "s|\${key_prefix}|tfaction_plan/|g" "$1"
}

bucket_policy_file="${dir}/policies/plan_file_bucket_policy.json.tftpl"
put_policy_file="${dir}/policies/plan_file_put_policy.json.tftpl"
for f in "$bucket_policy_file" "$put_policy_file" "${dir}/plan_file_s3.tf"; do
  [[ -f "$f" ]] || {
    echo "FAIL: missing ${f}"
    exit 1
  }
done
bucket_policy="$(render "$bucket_policy_file")"
put_policy="$(render "$put_policy_file")"
# BOXP-1114 (CD-04): identity policy and trust of the GitHub settings apply role.
github_apply_policy_file="${dir}/policies/github_apply_role_policy.json.tftpl"
github_apply_trust_file="${dir}/policies/github_apply_role_trust.json.tftpl"
for f in "$github_apply_policy_file" "$github_apply_trust_file"; do
  [[ -f "$f" ]] || fail "missing ${f}"
done
github_apply_policy="$(sed -e "s|\${plan_file_bucket}|${bucket}|g" -e "s|\${plan_file_key_pattern}|tfaction_plan/*/terraform/github/*|g" -e "s|\${state_bucket}|tfaction-state|g" -e "s|\${state_key_prefix}|terraform/github/|g" "$github_apply_policy_file" 2>/dev/null || echo '{"Statement":[]}')"
github_apply_trust="$(sed -e "s|\${oidc_provider_arn}|arn:aws:iam::${account}:oidc-provider/token.actions.githubusercontent.com|g" -e "s|\${repo}|boxp/arch|g" -e "s|\${environment}|github-terraform-apply|g" -e "s|\${workflow}|.github/workflows/apply.yaml|g" "$github_apply_trust_file" 2>/dev/null || echo '{"Statement":[]}')"
jq -e . >/dev/null <<<"$bucket_policy" || fail "the bucket policy is not JSON after rendering"
jq -e . >/dev/null <<<"$put_policy" || fail "the put policy is not JSON after rendering"
if grep -qF "\${" <<<"${bucket_policy}${put_policy}"; then
  fail "an unrendered template variable is left"
fi

# Identity policies (Allow only) per principal. ReadOnlyAccess grants s3:Get* and
# s3:List* on every resource; AdministratorAccess grants everything. The plan role
# also gets the new put policy under test, when the Terraform code attaches it.
identity_policies() {
  case "$1" in
    "$plan_role" | "$plan_role_v2" | "$tfmigrate_plan_role" | "$tfmigrate_plan_role_v2")
      if has_put_policy "$1"; then
        jq -n --argjson put "$put_policy" '[{Effect: "Allow", Action: ["s3:Get*", "s3:List*"], Resource: "*"}] + ($put.Statement | if type == "array" then . else [.] end)'
      else
        jq -n '[{Effect: "Allow", Action: ["s3:Get*", "s3:List*"], Resource: "*"}]'
      fi
      ;;
    "$apply_role")
      jq -n '[{Effect: "Allow", Action: "*", Resource: "*"}]'
      ;;
    "$github_apply_role")
      jq -c '.Statement | if type == "array" then . else [.] end' <<<"$github_apply_policy"
      ;;
    *) jq -n '[]' ;;
  esac
}

# decide PRINCIPAL ACTION KEY SECURE -> allow|deny
decide() {
  local principal="$1" action="$2" key="$3" secure="$4"
  jq -r -n \
    --argjson bp "$bucket_policy" \
    --argjson idp "$(identity_policies "$principal")" \
    --arg principal "$principal" --arg action "$action" \
    --arg resource "arn:aws:s3:::${bucket}/${key}" --arg secure "$secure" '
    def arr: if type == "array" then . else [.] end;
    def glob($s): . as $p | ($p | gsub("(?<c>[.+^$(){}|\\[\\]\\\\])"; "\\\(.c)") | gsub("\\*"; ".*") | gsub("\\?"; ".")) as $re | $s | test("^" + $re + "$");
    def matches_action: (.Action // [] | arr | any(glob($action))) and ((.NotAction // null) == null);
    def matches_resource: (.Resource // [] | arr | any(glob($resource)));
    def principal_ok: if has("Principal") then (.Principal == "*" or (.Principal.AWS // [] | arr | any(. == "*" or . == $principal))) else true end;
    def cond_ok:
      (.Condition // {}) | to_entries | all(
        .key as $op | .value | to_entries | all(
          .key as $k | (.value | arr) as $vals |
          (if $k == "aws:PrincipalArn" then $principal elif $k == "aws:SecureTransport" then $secure else error("unsupported condition key " + $k) end) as $actual |
          if $op == "ArnNotEquals" or $op == "StringNotEquals" then ($vals | all(. != $actual))
          elif $op == "ArnEquals" or $op == "StringEquals" then ($vals | any(. == $actual))
          elif $op == "Bool" then ($vals | any(tostring == $actual))
          else error("unsupported condition operator " + $op) end));
    def applies: matches_action and matches_resource and principal_ok and cond_ok;
    ($bp.Statement | arr) as $bs |
    if any($bs[]; .Effect == "Deny" and applies) then "deny"
    elif $principal != "anonymous" and any($idp[]; .Effect == "Allow" and applies) then "allow"
    elif any($bs[]; .Effect == "Allow" and applies) then "allow"
    else "deny" end'
}

check() {
  local label="$1" principal="$2" action="$3" key="$4" secure="$5" want="$6" got
  got="$(decide "$principal" "$action" "$key" "$secure")" || {
    fail "${label} evaluation error"
    return
  }
  if [[ "$got" == "$want" ]]; then
    echo "ok: ${label} ${action} ${key} -> ${got}"
  else
    fail "${label} ${action} ${key} (secure=${secure}) expected ${want}, got ${got}"
  fi
}

key="tfaction_plan/1/1/terraform/aws/t/plan.out"
check Q1 "$plan_role" s3:GetObject "$key" true deny
check Q1b "$plan_role" s3:GetObjectVersion "$key" true deny
check Q2 "$tfmigrate_plan_role" s3:GetObject "$key" true deny
check Q3 "$apply_role" s3:GetObject "$key" true allow
check Q4 "$apply_role" s3:GetObject "$key" false deny
# Spec section 13.2 (BOXP-991 TD-07, stage P3, O3): the old plan role no longer writes.
check O3 "$plan_role" s3:PutObject "$key" true deny
if has_put_policy "$plan_role"; then
  fail "O3b the old plan role still has the put policy"
else
  echo "ok: O3b the old plan role has no put policy"
fi
# O3c: the bucket policy write exception is only the v2 plan role (C2).
if [[ "$plan_writer_arns" == "[\"${plan_role_v2}\"]" ]]; then
  echo "ok: O3c only the v2 plan role is excepted from the write Deny"
else
  fail "O3c the write Deny exceptions are ${plan_writer_arns}, want only ${plan_role_v2}"
fi
check Q5b "$plan_role" s3:PutObject "$key" false deny
check Q6 "$plan_role" s3:PutObject other/x true deny
check Q7 "$tfmigrate_plan_role" s3:PutObject "$key" true deny
check Q8 "$apply_role" s3:PutObject "$key" true deny
check Q9 anonymous s3:GetObject "$key" true deny
# Spec section 13 (BOXP-991): the new plan role writes plan files (the only writer since
# stage P3), and neither new role reads.
check Q15 "$plan_role_v2" s3:PutObject "$key" true allow
check Q15b "$plan_role_v2" s3:PutObject "$key" false deny
check Q16 "$plan_role_v2" s3:GetObject "$key" true deny
check Q17 "$tfmigrate_plan_role_v2" s3:PutObject "$key" true deny
check Q17b "$tfmigrate_plan_role_v2" s3:GetObject "$key" true deny

# BOXP-1114 (CD-04, plan A): the GitHub settings apply role reads only the plan files
# of terraform/github/** targets, writes none, and the old apply role still reads.
gkey="tfaction_plan/1/1/terraform/github/arch/tfplan.binary"
check G1 "$github_apply_role" s3:GetObject "$gkey" true allow
check G1b "$github_apply_role" s3:GetObject "$gkey" false deny
check G2 "$github_apply_role" s3:GetObject "$key" true deny
check G3 "$github_apply_role" s3:PutObject "$gkey" true deny
check G4 "$apply_role" s3:GetObject "$gkey" true allow
check G5 "$plan_role_v2" s3:GetObject "$gkey" true deny
if grep -Eq 'plan_file_key_pattern[[:space:]]*=[[:space:]]*"\$\{local\.plan_file_key_prefix\}\*/terraform/github/\*"' "${dir}/github_apply_role.tf" 2>/dev/null; then
  echo "ok: G6 the plan file pattern of the GitHub apply role is tfaction_plan/*/terraform/github/*"
else
  fail "G6 the plan file pattern of the GitHub apply role is not tfaction_plan/*/terraform/github/*"
fi
# G7: no wildcard action, every S3 resource is under terraform/github/ (state)
# or the plan file bucket, and the only action on the state bucket itself is
# s3:ListBucket (key names, not contents).
if jq -e '[.Statement[] | (.Action | if type == "array" then . else [.] end)[]] | all(. != "*" and (startswith("s3:")))' <<<"$github_apply_policy" >/dev/null &&
  jq -e '[.Statement[] | (.Resource | if type == "array" then . else [.] end)[]] | all(. == "arn:aws:s3:::tfaction-state" or startswith("arn:aws:s3:::tfaction-state/terraform/github/") or startswith("arn:aws:s3:::'"${bucket}"'/tfaction_plan/"))' <<<"$github_apply_policy" >/dev/null &&
  jq -e '[.Statement[] | select(.Resource == "arn:aws:s3:::tfaction-state")] | all(.Action == "s3:ListBucket")' <<<"$github_apply_policy" >/dev/null; then
  echo "ok: G7 the GitHub apply role is limited to terraform/github/ state and plan files"
else
  fail "G7 the GitHub apply role policy reaches beyond terraform/github/ state and plan files"
fi
# G8: the trust is only the environment sub (main-only environment), from apply.yaml on main.
want_trust='[{"Effect":"Allow","Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{"token.actions.githubusercontent.com:aud":"sts.amazonaws.com","token.actions.githubusercontent.com:sub":"repo:boxp/arch:environment:github-terraform-apply","token.actions.githubusercontent.com:job_workflow_ref":"boxp/arch/.github/workflows/apply.yaml@refs/heads/main"}}}]'
got_trust="$(jq -cS '[.Statement | if type == "array" then .[] else . end | {Effect, Action, Condition}]' <<<"$github_apply_trust" 2>/dev/null || true)"
if [[ "$got_trust" == "$(jq -cS . <<<"$want_trust")" ]]; then
  echo "ok: G8 the GitHub apply role trusts only the github-terraform-apply environment"
else
  fail "G8 the GitHub apply role trust is ${got_trust}"
fi
# G9: the first apply of a new terraform/github/** target has no state yet. The S3
# backend reads it with GetObject/HeadObject, which carry no s3:prefix; S3 returns
# 404 (empty state) only when s3:ListBucket is allowed for that request, otherwise
# 403 and terraform init fails. So the ListBucket grant on the state bucket must not
# depend on s3:prefix (it reveals key names only, not state contents).
if jq -e '[.Statement[] | select(.Effect == "Allow" and ((.Action | if type == "array" then . else [.] end) | index("s3:ListBucket")) and .Resource == "arn:aws:s3:::tfaction-state")] | length == 1 and (.[0].Condition == null)' <<<"$github_apply_policy" >/dev/null; then
  echo "ok: G9 the GitHub apply role can tell a missing state (404) from a denied one"
else
  fail "G9 the GitHub apply role's ListBucket on tfaction-state depends on a condition (missing state would be 403)"
fi

# Q10: the new plan role policy allows only s3:PutObject on the prefix.
q10="$(jq -c '[.Statement | if type == "array" then .[] else . end | {Effect, Action: (.Action | if type == "array" then . else [.] end), Resource: (.Resource | if type == "array" then . else [.] end)}]' <<<"$put_policy")"
want_q10="[{\"Effect\":\"Allow\",\"Action\":[\"s3:PutObject\"],\"Resource\":[\"arn:aws:s3:::${bucket}/tfaction_plan/*\"]}]"
if [[ "$q10" == "$want_q10" ]]; then
  echo "ok: Q10 the plan role gets only s3:PutObject on the prefix"
else
  fail "Q10 the plan role policy is ${q10}, want ${want_q10}"
fi

# Q11 / R16: block public access (all four), ACLs disabled, the bucket name.
tf="${dir}/plan_file_s3.tf"
for attr in block_public_acls block_public_policy ignore_public_acls restrict_public_buckets; do
  if grep -Eq "^[[:space:]]*${attr}[[:space:]]*=[[:space:]]*true[[:space:]]*$" "$tf"; then
    echo "ok: Q11 ${attr} = true"
  else
    fail "Q11 ${attr} is not true"
  fi
done
if grep -Eq 'object_ownership[[:space:]]*=[[:space:]]*"BucketOwnerEnforced"' "$tf"; then
  echo "ok: R16 ACLs disabled"
else
  fail "R16 object_ownership is not BucketOwnerEnforced"
fi
if grep -Eq "bucket[[:space:]]*=[[:space:]]*\"${bucket}\"" "$tf"; then
  echo "ok: R16 bucket name"
else
  fail "R16 bucket name is not ${bucket}"
fi

# Prints the body of one top-level resource block of plan_file_s3.tf, so the
# checks below cannot match text of a later resource.
resource_block() {
  awk -v hdr="resource \"$1\" \"$2\" {" '
    index($0, hdr) == 1 { inside = 1; next }
    inside && /^}/ { exit }
    inside { print }
  ' "$tf"
}

# Q13 / R23: versioning keeps a plan file overwritten by another run's plan role.
versioning="$(resource_block aws_s3_bucket_versioning plan_file)"
if grep -Eq '^[[:space:]]*status[[:space:]]*=[[:space:]]*"Enabled"[[:space:]]*$' <<<"$versioning" &&
  grep -Eq '^[[:space:]]*bucket[[:space:]]*=[[:space:]]*aws_s3_bucket\.plan_file\.id[[:space:]]*$' <<<"$versioning"; then
  echo "ok: Q13 versioning Enabled"
else
  fail "Q13 versioning of the bucket is not Enabled"
fi
# Q14 / R20 / R23: under the plan file prefix, current and noncurrent versions
# expire after 30 days.
lifecycle="$(resource_block aws_s3_bucket_lifecycle_configuration plan_file)"
if grep -Eq '^[[:space:]]*prefix[[:space:]]*=[[:space:]]*local\.plan_file_key_prefix[[:space:]]*$' <<<"$lifecycle" &&
  grep -Eq "^[[:space:]]*plan_file_key_prefix[[:space:]]*=[[:space:]]*\"tfaction_plan/\"" "$tf"; then
  echo "ok: Q14 lifecycle rule targets tfaction_plan/"
else
  fail "Q14 lifecycle rule does not target tfaction_plan/"
fi
if grep -Pzo '(?s)expiration \{\s*days\s*=\s*30\s*\}' <<<"$lifecycle" >/dev/null; then
  echo "ok: Q14 current versions expire after 30 days"
else
  fail "Q14 current versions do not expire after 30 days"
fi
if grep -Pzo '(?s)noncurrent_version_expiration \{\s*noncurrent_days\s*=\s*30\s*\}' <<<"$lifecycle" >/dev/null; then
  echo "ok: Q14 noncurrent versions expire after 30 days"
else
  fail "Q14 noncurrent versions do not expire after 30 days"
fi
# R26: the plan role gets PutObject only after the bucket policy (read Deny) and
# versioning exist, so no plan file is written before they apply. Since stage P3
# (spec section 13.2, C2) the only plan role with the grant is the v2 one.
put_grant="$(tf="${dir}/plan_role_v2.tf" resource_block aws_iam_role_policy terraform_plan_v2_put_plan_file)"
if grep -Pzo '(?s)depends_on\s*=\s*\[[^]]*aws_s3_bucket_policy\.plan_file[^]]*\]' <<<"$put_grant" >/dev/null &&
  grep -Pzo '(?s)depends_on\s*=\s*\[[^]]*aws_s3_bucket_versioning\.plan_file[^]]*\]' <<<"$put_grant" >/dev/null; then
  echo "ok: R26 PutObject grant depends on bucket policy and versioning"
else
  fail "R26 PutObject grant does not depend on bucket policy and versioning"
fi

if [[ "$failures" -ne 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all passed"
