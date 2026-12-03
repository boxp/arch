#!/usr/bin/env bash
# Check the plan of the one-time Tailscale identity job in apply.yaml (BOXP-937, stage 3 PR-A).
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 7 (rules R1-R6).
#
# Inputs (environment):
#   PLAN_JSON         path to `terraform show -json <planfile>` output
#   EXPECTED_ADDRESS  the only resource that may change (created), e.g.
#                     tailscale_federated_identity.github_actions_arch_ci_plan_pr
#   EXPECTED_OUTPUT   the only output that may change (created)
#   GITHUB_OUTPUT     receives decision=apply|noop|reject
# Exit status: 0 for apply/noop, 1 for reject (nothing may be applied).
set -euo pipefail

: "${PLAN_JSON:?}" "${EXPECTED_ADDRESS:?}" "${EXPECTED_OUTPUT:?}" "${GITHUB_OUTPUT:?}"

decide() {
  echo "decision=$1" >>"$GITHUB_OUTPUT"
  echo "decision=$1: $2"
  if [ "$1" = reject ]; then
    exit 1
  fi
  exit 0
}

# R1: the plan must be readable JSON and not errored.
if ! jq -e 'type == "object"' "$PLAN_JSON" >/dev/null 2>&1; then
  decide reject "the plan JSON cannot be read"
fi
if [ "$(jq -r '.errored // false' "$PLAN_JSON")" != false ]; then
  decide reject "the plan is errored"
fi

# A change is any action other than no-op (a data source read counts as a change).
# A no-op that moves (previous_address) or imports (change.importing) an existing
# resource still changes the state, so it counts as a change too.
resources="$(jq -c '[(.resource_changes // [])[]
  | select(.change.actions != ["no-op"] or .previous_address != null or .change.importing != null)]' "$PLAN_JSON")"
outputs="$(jq -c '[(.output_changes // {}) | to_entries[] | select(.value.actions != ["no-op"])]' "$PLAN_JSON")"
resource_count="$(jq 'length' <<<"$resources")"
output_count="$(jq 'length' <<<"$outputs")"

# R2: nothing to change (already created).
if [ "$resource_count" -eq 0 ] && [ "$output_count" -eq 0 ]; then
  decide noop "no resource or output changes"
fi

# R3: exactly one change, the creation of the expected federated identity.
if [ "$resource_count" -ne 1 ]; then
  decide reject "expected exactly 1 resource change, got ${resource_count}: $(jq -c '[.[] | {address, actions: .change.actions}]' <<<"$resources")"
fi
if ! jq -e --arg addr "$EXPECTED_ADDRESS" '.[0]
    | .address == $addr and .mode == "managed"
      and .type == "tailscale_federated_identity" and .change.actions == ["create"]' \
  <<<"$resources" >/dev/null; then
  decide reject "the resource change is not the creation of ${EXPECTED_ADDRESS}: $(jq -c '.[0] | {address, actions: .change.actions}' <<<"$resources")"
fi

# R4: the created identity is read only, tagged tag:subnet-router only, and trusts only
# boxp/arch pull_request runs against main (design BOXP-934 5.1). workflow_ref and
# job_workflow_ref are optional but, when present, must be the design values.
if ! jq -e '.[0].change.after
    | (.scopes | type == "array" and length > 0 and all(.[]; type == "string" and endswith(":read")))
      and .tags == ["tag:subnet-router"]
      and .issuer == "https://token.actions.githubusercontent.com"
      and .subject == "repo:boxp/arch:pull_request"
      and (.custom_claim_rules | type == "object"
        and .repository == "boxp/arch" and .event_name == "pull_request" and .base_ref == "main"
        and (del(.repository, .event_name, .base_ref) | to_entries
          | all(.[]; . == {key: "workflow_ref", value: "boxp/arch/.github/workflows/test.yaml@refs/pull/*/merge"}
              or . == {key: "job_workflow_ref", value: "boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/*/merge"})))' \
  <<<"$resources" >/dev/null; then
  decide reject "the new identity is not read only for boxp/arch pull_request on main: $(jq -c '.[0].change.after | {scopes, tags, issuer, subject, custom_claim_rules}' <<<"$resources")"
fi

# R5: exactly one output change, the creation of the expected output.
if ! jq -e --arg name "$EXPECTED_OUTPUT" \
  'length == 1 and .[0].key == $name and .[0].value.actions == ["create"]' \
  <<<"$outputs" >/dev/null; then
  decide reject "expected only the creation of output ${EXPECTED_OUTPUT}: $(jq -c '[.[] | {name: .key, actions: .value.actions}]' <<<"$outputs")"
fi

# R5 (cont.): the output is printed after apply, so it must not be sensitive and must refer
# only to the new identity id (the non-secret client ID).
if ! jq -e --arg name "$EXPECTED_OUTPUT" '.[0].value.after_sensitive == false' <<<"$outputs" >/dev/null; then
  decide reject "output ${EXPECTED_OUTPUT} is sensitive or its sensitivity is unknown"
fi
if ! jq -e --arg name "$EXPECTED_OUTPUT" --arg addr "$EXPECTED_ADDRESS" '.configuration.root_module.outputs[$name]
    | type == "object" and .sensitive != true
      and (.expression.references | type == "array"
        and index($addr + ".id") != null and all(.[]; . == $addr + ".id" or . == $addr))' \
  "$PLAN_JSON" >/dev/null; then
  decide reject "output ${EXPECTED_OUTPUT} is not a non-sensitive reference to ${EXPECTED_ADDRESS}.id"
fi

# R6: nothing other than the resource change may run at create or apply time:
# no provisioners anywhere in the configuration (modules included) and no
# Terraform action invocations (immediate or deferred) anywhere in the plan.
if ! jq -e '[.configuration // {} | .. | objects | select(has("provisioners")) | .provisioners
      | select(. != null and . != [])] | length == 0' "$PLAN_JSON" >/dev/null; then
  decide reject "the configuration has provisioners"
fi
if ! jq -e '[.. | objects | to_entries[] | select(.key | test("action_invocations$")) | .value
      | select(. != null and . != [] and . != {})] | length == 0' "$PLAN_JSON" >/dev/null; then
  decide reject "the plan has action invocations"
fi

decide apply "only ${EXPECTED_ADDRESS} and output ${EXPECTED_OUTPUT} are created"
