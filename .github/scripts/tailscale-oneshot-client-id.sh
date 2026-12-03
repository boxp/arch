#!/usr/bin/env bash
# Print the client ID of the Tailscale identity created by the one-time job (BOXP-937, stage 3 PR-A).
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 7 (rule R7).
#
# The plan JSON cannot tell `value = x.id` from `value = substr(x.id, 0, 4)`, so the value
# printed here comes from the applied resource's own `id` in the state, and is printed only
# when the non-sensitive output has exactly that value.
#
# Inputs (environment):
#   STATE_JSON        path to `terraform show -json` output after apply
#   EXPECTED_ADDRESS  address of the created tailscale_federated_identity
#   EXPECTED_OUTPUT   name of the output that should expose its id
# Output: the client ID on stdout (exit 0), or nothing on stdout (exit 1).
set -euo pipefail

: "${STATE_JSON:?}" "${EXPECTED_ADDRESS:?}" "${EXPECTED_OUTPUT:?}"

if ! id="$(jq -er --arg addr "$EXPECTED_ADDRESS" --arg name "$EXPECTED_OUTPUT" '
    ([.values.root_module.resources // [] | .[] | select(.address == $addr and .mode == "managed")]) as $r
    | .values.outputs[$name] as $o
    | if ($r | length) == 1
        and ($r[0].values.id | type == "string" and length > 0)
        and ($o | type == "object") and $o.sensitive == false and $o.value == $r[0].values.id
      then $r[0].values.id else error("mismatch") end' "$STATE_JSON" 2>/dev/null)"; then
  echo "the state does not show ${EXPECTED_ADDRESS}.id as the non-sensitive output ${EXPECTED_OUTPUT}" >&2
  exit 1
fi
printf '%s\n' "$id"
