#!/usr/bin/env bash
# Check the plan of the one-time Tailscale identity job in apply.yaml (BOXP-937, stage 3 PR-A).
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 7 (rules R1-R5).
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
resources="$(jq -c '[(.resource_changes // [])[] | select(.change.actions != ["no-op"])]' "$PLAN_JSON")"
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

# R4: the created identity is read only, tagged tag:subnet-router only, for boxp/arch on GitHub.
if ! jq -e '.[0].change.after
    | (.scopes | type == "array" and length > 0 and all(.[]; type == "string" and endswith(":read")))
      and .tags == ["tag:subnet-router"]
      and .issuer == "https://token.actions.githubusercontent.com"
      and (.subject | type == "string" and startswith("repo:boxp/arch:"))' \
  <<<"$resources" >/dev/null; then
  decide reject "the new identity is not read only for boxp/arch: $(jq -c '.[0].change.after | {scopes, tags, issuer, subject}' <<<"$resources")"
fi

# R5: exactly one output change, the creation of the expected output.
if ! jq -e --arg name "$EXPECTED_OUTPUT" \
  'length == 1 and .[0].key == $name and .[0].value.actions == ["create"]' \
  <<<"$outputs" >/dev/null; then
  decide reject "expected only the creation of output ${EXPECTED_OUTPUT}: $(jq -c '[.[] | {name: .key, actions: .value.actions}]' <<<"$outputs")"
fi

decide apply "only ${EXPECTED_ADDRESS} and output ${EXPECTED_OUTPUT} are created"
