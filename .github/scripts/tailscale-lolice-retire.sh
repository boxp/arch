#!/usr/bin/env bash
# One-time retire of the resources of terraform/tailscale/lolice (BOXP-1081 CD-03).
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 14 (rules T2-T6).
#
# Run in terraform/tailscale/lolice with the apply credentials. The PR plan of this
# target stays paused (section 8): its plan would put prior_state secrets into the
# public log and artifacts. So nothing terraform prints is shown here (T2); only the
# expected addresses (names in the public HCL), counts and phase names are. A line of
# the state list that is not an expected address is counted, never shown, and always
# stops the run (T3): it is neither filtered away nor taken for an empty state.
#
# - The tailnet policy file (tailscale_acl.this) is only dropped from the state, not
#   destroyed: destroying it resets the policy of the whole tailnet (T4).
# - The apply identity is the credential of this run, so it is destroyed last, and only
#   after everything else is gone (T5).
set -euo pipefail

ACL=tailscale_acl.this
SELF=tailscale_federated_identity.github_actions_arch_apply
EXPECTED=(
  "$ACL"
  "$SELF"
  aws_ssm_parameter.operator_oauth_client_id
  aws_ssm_parameter.operator_oauth_client_secret
  aws_ssm_parameter.subnet_router_auth_key
  tailscale_federated_identity.github_actions_arch_ci_plan
  tailscale_federated_identity.github_actions_arch_ci_plan_pr
  tailscale_federated_identity.github_actions_arch_plan
  tailscale_federated_identity.github_actions_argocd_diff
  tailscale_tailnet_key.subnet_router
)

quiet() { "$@" >/dev/null 2>&1; }
fail() {
  echo "::error::tailscale-lolice-retire: $1"
  exit 1
}

# Every non-empty line of the state list, unfiltered. Not for display: use show.
state_addresses() {
  local raw
  raw="$(terraform state list 2>/dev/null)" || return 1
  grep -v '^[[:space:]]*$' <<<"$raw" || true
}
expected_of() { grep -xFf <(printf '%s\n' "${EXPECTED[@]}") <<<"$1" || true; }
unexpected_count() {
  if [[ -z "$1" ]]; then
    echo 0
    return
  fi
  grep -cvxFf <(printf '%s\n' "${EXPECTED[@]}") <<<"$1" || true
}
# Shows the expected addresses of a list and only the count of the other lines.
show() {
  local line known
  known="$(expected_of "$1")"
  if [[ -n "$known" ]]; then
    while IFS= read -r line; do echo "  - ${line}"; done <<<"$known"
  fi
  echo "  unexpected: $(unexpected_count "$1")"
}
destroy() {
  local args=()
  for a in "$@"; do args+=("-target=${a}"); done
  quiet terraform destroy -auto-approve -input=false -lock-timeout=5m "${args[@]}"
}

quiet terraform init -input=false -lockfile=readonly || fail "terraform init failed"

addresses="$(state_addresses)" || fail "cannot list the state"
if [[ -z "$addresses" ]]; then
  echo "state is already empty: nothing to do"
  exit 0
fi
echo "state before:"
show "$addresses"

# T3: stop before any change when the state holds something this script does not know.
if [[ "$(unexpected_count "$addresses")" -ne 0 ]]; then
  fail "the state holds unexpected resources; nothing was changed"
fi

# T4: keep the tailnet policy file, drop it from the state only.
if grep -qxF "$ACL" <<<"$addresses"; then
  quiet terraform state rm "$ACL" || fail "state rm of ${ACL} failed; nothing was destroyed"
  echo "dropped from the state without destroying: ${ACL}"
fi

# T5 phase 1: everything except the credential of this run.
mapfile -t others < <(grep -vxF -e "$ACL" -e "$SELF" <<<"$addresses" || true)
if [[ "${#others[@]}" -gt 0 ]]; then
  if ! destroy "${others[@]}"; then
    echo "state after the failed phase 1:"
    if after="$(state_addresses)"; then show "$after"; else echo "  (cannot list)"; fi
    fail "phase 1 (resources other than the apply identity) failed; the apply identity was not touched"
  fi
  echo "phase 1 destroyed ${#others[@]} resource(s)"
fi

remaining="$(state_addresses)" || fail "cannot list the state after phase 1"
if [[ -n "$remaining" && "$remaining" != "$SELF" ]]; then
  echo "state after phase 1:"
  show "$remaining"
  fail "resources other than the apply identity remain; the apply identity was not touched"
fi

# T5 phase 2: the apply identity itself.
if [[ "$remaining" == "$SELF" ]]; then
  destroy "$SELF" || fail "phase 2 (the apply identity) failed; check the trust credential in the Tailscale admin console"
  echo "phase 2 destroyed the apply identity"
fi

# T6
final="$(state_addresses)" || fail "cannot list the state after phase 2"
if [[ -n "$final" ]]; then
  echo "state after phase 2:"
  show "$final"
  fail "the state is not empty"
fi
echo "state after: empty (tailnet policy file kept as is)"
