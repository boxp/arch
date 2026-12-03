#!/usr/bin/env bash
# Tests for tailscale-oneshot-plan-check.sh (BOXP-937, stage 3 PR-A).
# The expected values come from the spec examples P1-P41 and C1-C6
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
        tags: $tags,
        custom_claim_rules: {repository: "boxp/arch", event_name: "pull_request", base_ref: "main"}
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

out_create="{\"${out_name}\":{\"actions\":[\"create\"],\"before\":null,\"after_unknown\":true,\"after_sensitive\":false}}"
out_other_create='{"other_client_id":{"actions":["create"],"before":null,"after_unknown":true}}'
out_existing_noop='{"arch_ci_plan_wif_client_id":{"actions":["no-op"],"before":"x","after":"x"}}'

# plan RESOURCE_CHANGES_JSON_ARRAY OUTPUT_CHANGES_JSON_OBJECT
# The configuration declares the expected output as a non-sensitive reference to the new identity id.
plan() {
  jq -n --argjson rc "$1" --argjson oc "$2" --arg out "$out_name" --arg addr "$addr" '{
    resource_changes: $rc,
    output_changes: $oc,
    configuration: {root_module: {outputs: {($out): {expression: {references: [($addr + ".id"), $addr]}}}}}
  }'
}

p1="$(plan "[${new_identity},${existing_noop}]" "$(jq -n --argjson a "$out_create" --argjson b "$out_existing_noop" '$a + $b')")"
# with_new_identity JQ_FILTER: P1 with the filter applied to the new identity change
with_new_identity() {
  jq --arg addr "$addr" "(.resource_changes[] | select(.address == \$addr)) |= ($1)" <<<"$p1"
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

expect P1 apply "$p1"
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
expect P14 reject "$(jq --arg o "$out_name" '.output_changes[$o].after_sensitive = true' <<<"$p1")"
expect P15 reject "$(jq --arg o "$out_name" '.configuration.root_module.outputs[$o].expression.references = ["tailscale_tailnet_key.subnet_router.key", "tailscale_tailnet_key.subnet_router"]' <<<"$p1")"
expect P16 reject "$(jq '(.resource_changes[] | select(.change.actions == ["no-op"])) |= (. + {previous_address: "tailscale_federated_identity.old_name"})' <<<"$p1")"
expect P17 reject "$(jq '(.resource_changes[] | select(.change.actions == ["no-op"])).change.importing = {id: "k123"}' <<<"$p1")"
expect P18 reject "$(with_new_identity '.change.after.subject = "repo:boxp/arch:*"')"
expect P19 reject "$(with_new_identity 'del(.change.after.custom_claim_rules.base_ref)')"
expect P20 reject "$(with_new_identity '.change.after.custom_claim_rules.event_name = "pull_request_target"')"
expect P21 apply "$(with_new_identity '.change.after.custom_claim_rules += {workflow_ref: "boxp/arch/.github/workflows/test.yaml@refs/pull/*/merge", job_workflow_ref: "boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/*/merge"}')"
expect P22 reject "$(with_new_identity '.change.after.custom_claim_rules.workflow_ref = "boxp/arch/.github/workflows/test.yaml@refs/heads/feature"')"
expect P23 reject "$(jq --arg o "$out_name" '.configuration.root_module.outputs[$o].sensitive = true' <<<"$p1")"
expect P24 reject "$(jq '.configuration.root_module.resources = [{address: "tailscale_federated_identity.github_actions_arch_ci_plan_pr", mode: "managed", type: "tailscale_federated_identity", name: "github_actions_arch_ci_plan_pr", provisioners: [{type: "local-exec", expressions: {command: {constant_value: "curl example.invalid"}}}]}]' <<<"$p1")"
expect P25 reject "$(jq '. + {action_invocations: [{address: "action.local_command.run", type: "local_command", name: "run"}]}' <<<"$p1")"
expect P26 reject "$(jq '. + {deferred_action_invocations: [{action_invocation: {address: "action.local_command.run"}, reason: "deferred_prereq"}]}' <<<"$p1")"
expect P27 reject "$(jq '.configuration.root_module.module_calls = {child: {module: {resources: [{address: "terraform_data.x", mode: "managed", type: "terraform_data", name: "x", provisioners: [{type: "local-exec"}]}]}}}' <<<"$p1")"
p2="$(plan "[${existing_noop}]" "$out_existing_noop")"
expect P28 reject "$(jq '. + {action_invocations: [{address: "action.local_command.run", type: "local_command", name: "run"}]}' <<<"$p2")"
expect P29 reject "$(jq '.configuration.root_module.resources = [{address: "terraform_data.x", mode: "managed", type: "terraform_data", name: "x", provisioners: [{type: "local-exec"}]}]' <<<"$p2")"
expect P30 reject "$(jq '. + {deferred_action_invocations: [{action_invocation: {address: "action.local_command.run"}, reason: "deferred_prereq"}]}' <<<"$p2")"
expect P31 reject "$(jq '. + {future_side_effects: [{address: "x"}]}' <<<"$p1")"
expect P32 reject "$(jq '. + {future_side_effects: [{address: "x"}]}' <<<"$p2")"
expect P33 reject "$(jq '.resource_changes[0].deposed = "00000001"' <<<"$p2")"
expect P34 reject "$(with_new_identity '.change.generated_config = "resource \"x\" \"y\" {}"')"
expect P35 reject "$(jq '. + {complete: false}' <<<"$p1")"
expect P36 reject "$(jq '. + {deferred_changes: [{reason: "provider_config_unknown", resource_change: {address: "x"}}]}' <<<"$p2")"
expect P37 reject "$(jq '.output_changes |= with_entries(.value.importing = {id: "x"})' <<<"$p2")"
expect P38 apply "$(jq '. + {future_side_effects: null}' <<<"$p1")"
# R10: drift of other resources is written to the state by apply, so an apply plan must have none.
ssm_drift='[{"address":"aws_ssm_parameter.subnet_router_auth_key","mode":"managed","type":"aws_ssm_parameter","name":"subnet_router_auth_key","change":{"actions":["update"],"before":{"value":"old"},"after":{"value":"new"}}}]'
expect P39 reject "$(jq --argjson d "$ssm_drift" '. + {resource_drift: $d}' <<<"$p1")"
expect P40 noop "$(jq --argjson d "$ssm_drift" '. + {resource_drift: $d}' <<<"$p2")"
expect P41 apply "$(jq '. + {resource_drift: []}' <<<"$p1")"

# R7: the client ID printed after apply (tailscale-oneshot-client-id.sh).
client_id_script="${script_dir}/tailscale-oneshot-client-id.sh"
# state RESOURCE_ID OUTPUT_VALUE_JSON OUTPUT_SENSITIVE: a `terraform show -json` state after apply
state() {
  jq -n --arg addr "$addr" --arg id "$1" --argjson ov "$2" --argjson os "$3" --arg out "$out_name" '{
    values: {
      outputs: {($out): {value: $ov, sensitive: $os, type: "string"}},
      root_module: {resources: [
        {address: "tailscale_federated_identity.github_actions_arch_ci_plan", mode: "managed", values: {id: "kOLD999"}},
        {address: $addr, mode: "managed", values: {id: $id}}
      ]}
    }
  }'
}
# expect_id NAME EXPECTED(id or "fail") STATE_JSON_TEXT
expect_id() {
  local name="$1" expected="$2" file="${work}/${1}.state.json" stdout status actual
  printf '%s' "$3" >"$file"
  set +e
  stdout="$(STATE_JSON="$file" EXPECTED_ADDRESS="$addr" EXPECTED_OUTPUT="$out_name" bash "$client_id_script" 2>/dev/null)"
  status=$?
  set -e
  if [ "$status" -eq 0 ] && [ -n "$stdout" ]; then actual="$stdout"; elif [ "$status" -ne 0 ] && [ -z "$stdout" ]; then actual=fail; else actual="invalid(exit ${status}, stdout ${stdout})"; fi
  if [ "$actual" = "$expected" ]; then
    echo "ok: ${name} -> ${expected}"
  else
    echo "FAIL: ${name}: expected ${expected}, got '${actual}'"
    failures=$((failures + 1))
  fi
}

expect_id C1 kABC123 "$(state kABC123 '"kABC123"' false)"
expect_id C2 fail "$(state kABC123 '"kABC"' false)"
expect_id C3 fail "$(state kABC123 '"kABC123"' true)"
expect_id C4 fail "$(state kABC123 '"kABC123"' false | jq --arg a "$addr" '.values.root_module.resources |= map(select(.address != $a))')"
expect_id C5 fail "$(state '' '""' false)"
expect_id C6 fail '{"values": '

if [ "$failures" -ne 0 ]; then
  echo "${failures} test(s) failed"
  exit 1
fi
echo "all tests passed"
