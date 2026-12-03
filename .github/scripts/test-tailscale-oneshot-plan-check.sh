#!/usr/bin/env bash
# Tests for tailscale-oneshot-plan-check.sh (BOXP-937, stage 3 PR-A).
# The expected values come from the spec examples P1-P13
# (Obsidian: Projects/arch-required-ci-migration/spec.md section 7), not from the script.
# Usage: .github/scripts/test-tailscale-oneshot-plan-check.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="${script_dir}/tailscale-oneshot-plan-check.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

addr='tailscale_federated_identity.github_actions_arch_ci_plan_pr'
out_name='arch_ci_plan_pr_wif_client_id'
failures=0

# identity NAME ACTIONS_JSON SCOPES_JSON TAGS_JSON SUBJECT
identity() {
  jq -n --arg name "$1" --argjson actions "$2" --argjson scopes "$3" --argjson tags "$4" --arg subject "$5" '{
    address: ("tailscale_federated_identity." + $name),
    mode: "managed",
    type: "tailscale_federated_identity",
    name: $name,
    change: {
      actions: $actions,
      before: null,
      after: {
        issuer: "https://token.actions.githubusercontent.com",
        subject: $subject,
        scopes: $scopes,
        tags: $tags
      }
    }
  }'
}

read_scopes='["policy_file:read","devices:core:read","devices:posture_attributes:read","auth_keys:read","federated_keys:read"]'
subnet='["tag:subnet-router"]'
pr_subject='repo:boxp/arch:pull_request'

new_identity="$(identity github_actions_arch_ci_plan_pr '["create"]' "$read_scopes" "$subnet" "$pr_subject")"
existing_noop="$(identity github_actions_arch_ci_plan '["no-op"]' "$read_scopes" "$subnet" 'repo:boxp/arch:*')"
key_replace='{"address":"tailscale_tailnet_key.subnet_router","mode":"managed","type":"tailscale_tailnet_key","name":"subnet_router","change":{"actions":["delete","create"],"before":{},"after":{}}}'
ssm_update='{"address":"aws_ssm_parameter.subnet_router_auth_key","mode":"managed","type":"aws_ssm_parameter","name":"subnet_router_auth_key","change":{"actions":["update"],"before":{},"after":{}}}'

out_create="{\"${out_name}\":{\"actions\":[\"create\"],\"before\":null,\"after_unknown\":true}}"
out_other_create='{"other_client_id":{"actions":["create"],"before":null,"after_unknown":true}}'
out_existing_noop='{"arch_ci_plan_wif_client_id":{"actions":["no-op"],"before":"x","after":"x"}}'

# plan RESOURCE_CHANGES_JSON_ARRAY OUTPUT_CHANGES_JSON_OBJECT
plan() {
  jq -n --argjson rc "$1" --argjson oc "$2" '{format_version: "1.2", resource_changes: $rc, output_changes: $oc}'
}

# expect NAME EXPECTED(apply|noop|reject) PLAN_JSON_TEXT
expect() {
  local name="$1" expected="$2" file="${work}/${1}.json" out_file="${work}/${1}.out" stdout status actual
  printf '%s' "$3" >"$file"
  : >"$out_file"
  set +e
  stdout="$(PLAN_JSON="$file" EXPECTED_ADDRESS="$addr" EXPECTED_OUTPUT="$out_name" GITHUB_OUTPUT="$out_file" bash "$check" 2>&1)"
  status=$?
  set -e
  # A reject must be an explicit decision (exit 1 and decision=reject), not a crash.
  actual="$(sed -n "s/^decision=//p" "$out_file" | tail -n 1)"
  case "$actual:$status" in
    apply:0 | noop:0 | reject:1) ;;
    *) actual="invalid($actual,exit $status)" ;;
  esac
  if [ "$actual" = "$expected" ]; then
    echo "ok: ${name} -> ${expected}"
  else
    echo "FAIL: ${name}: expected ${expected}, got '${actual}' (exit ${status})"
    printf '    %s\n' "$stdout"
    failures=$((failures + 1))
  fi
}

expect P1 apply "$(plan "[${new_identity},${existing_noop}]" "$(jq -n --argjson a "$out_create" --argjson b "$out_existing_noop" '$a + $b')")"
expect P2 noop "$(plan "[${existing_noop}]" "$out_existing_noop")"
expect P3 reject "$(plan "[${new_identity},${key_replace}]" "$out_create")"
expect P4 reject "$(plan "[$(identity github_actions_arch_ci_plan_pr '["create"]' '["policy_file:read","auth_keys"]' "$subnet" "$pr_subject")]" "$out_create")"
expect P5 reject "$(plan "[$(identity github_actions_arch_ci_plan_pr '["create"]' "$read_scopes" '["tag:subnet-router","tag:ci"]' "$pr_subject")]" "$out_create")"
expect P6 reject "$(plan "[$(identity github_actions_arch_ci_plan '["update"]' "$read_scopes" "$subnet" 'repo:boxp/arch:*')]" "$out_existing_noop")"
expect P7 reject "$(plan "[$(identity something_else '["create"]' "$read_scopes" "$subnet" "$pr_subject")]" "$out_create")"
expect P8 reject "$(plan "[${new_identity}]" "$out_existing_noop")"
expect P9 reject "$(plan "[${new_identity}]" "$(jq -n --argjson a "$out_create" --argjson b "$out_other_create" '$a + $b')")"
expect P10 reject "$(plan "[${new_identity}]" "$out_create" | jq '. + {errored: true}')"
expect P11 reject '{"resource_changes": ['
expect P12 reject "$(plan "[$(identity github_actions_arch_ci_plan_pr '["create"]' "$read_scopes" "$subnet" 'repo:other/arch:pull_request')]" "$out_create")"
expect P13 reject "$(plan "[${new_identity},${ssm_update}]" "$out_create")"

if [ "$failures" -ne 0 ]; then
  echo "${failures} test(s) failed"
  exit 1
fi
echo "all tests passed"
