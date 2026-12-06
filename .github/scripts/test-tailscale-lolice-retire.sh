#!/usr/bin/env bash
# Tests the one-time retire script of terraform/tailscale/lolice (BOXP-1081).
# Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 14, rules T2-T6, examples X1-X10), not from the implementation.
# A stand-in `terraform` keeps the state as a list of addresses, logs every call and
# prints a secret-like string on stdout and stderr for every command (`state list`
# prints it on stderr only: its stdout is the list itself, as with the real terraform).
# The conditions given to expect are evaluated later by eval, so they stay in single quotes.
# shellcheck disable=SC2016
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="${script_dir}/tailscale-lolice-retire.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0

ACL=tailscale_acl.this
SELF=tailscale_federated_identity.github_actions_arch_apply
OTHERS=(
  aws_ssm_parameter.operator_oauth_client_id
  aws_ssm_parameter.operator_oauth_client_secret
  aws_ssm_parameter.subnet_router_auth_key
  tailscale_federated_identity.github_actions_arch_ci_plan
  tailscale_federated_identity.github_actions_arch_ci_plan_pr
  tailscale_federated_identity.github_actions_arch_plan
  tailscale_federated_identity.github_actions_argocd_diff
  tailscale_tailnet_key.subnet_router
)
SECRET='tskey-auth-LEAKED-VALUE'

mkdir -p "${work}/bin"
cat >"${work}/bin/terraform" <<'STUB'
#!/usr/bin/env bash
# Stand-in terraform. STATE: file with one address per line. CALLS: call log.
# FAIL_DESTROY_N: the Nth destroy call fails without changing the state.
# LEAVE_AFTER_DESTROY: a line added to the state by every destroy.
set -euo pipefail
[[ "$*" == "state list" ]] || echo "stdout ${SECRET}"
echo "stderr ${SECRET}" >&2
echo "$*" >>"$CALLS"
case "$1" in
  init) exit 0 ;;
  state)
    case "$2" in
      list) cat "$STATE" ;;
      rm) shift 2; for a in "$@"; do [[ "$a" == -* ]] || { grep -vxF "$a" "$STATE" >"${STATE}.new" || true; mv "${STATE}.new" "$STATE"; }; done ;;
      *) exit 2 ;;
    esac ;;
  destroy)
    n="$(grep -c '^destroy' "$CALLS")"
    if [[ "${FAIL_DESTROY_N:-0}" == "$n" ]]; then exit 1; fi
    targets=()
    for a in "$@"; do [[ "$a" == -target=* ]] && targets+=("${a#-target=}"); done
    if [[ "${#targets[@]}" -eq 0 ]]; then : >"$STATE"; else
      for t in "${targets[@]}"; do grep -vxF "$t" "$STATE" >"${STATE}.new" || true; mv "${STATE}.new" "$STATE"; done
    fi
    if [[ -n "${LEAVE_AFTER_DESTROY:-}" ]]; then echo "$LEAVE_AFTER_DESTROY" >>"$STATE"; fi ;;
  *) exit 2 ;;
esac
STUB
chmod +x "${work}/bin/terraform"

# run <case> <fail_destroy_n> <address>... ; sets rc, out, and the files state/calls.
run() {
  local name="$1" fail="$2"
  shift 2
  export STATE="${work}/${name}.state" CALLS="${work}/${name}.calls" SECRET
  : >"$CALLS"
  if [[ "$#" -gt 0 ]]; then printf '%s\n' "$@" >"$STATE"; else : >"$STATE"; fi
  set +e
  out="$(FAIL_DESTROY_N="$fail" LEAVE_AFTER_DESTROY="${leave:-}" PATH="${work}/bin:${PATH}" bash "$script" 2>&1)"
  rc=$?
  set -e
}

expect() {
  local label="$1" cond="$2" line
  if eval "$cond"; then echo "ok: ${label}"; else
    echo "FAIL: ${label} (rc=${rc})"
    while IFS= read -r line; do echo "  out: ${line}"; done <<<"$out"
    sed 's/^/  call: /' "$CALLS"
    failures=$((failures + 1))
  fi
}
destroys() { grep -c '^destroy' "$CALLS" || true; }
state_rms() { grep -c '^state rm' "$CALLS" || true; }
destroy_line() { grep '^destroy' "$CALLS" | sed -n "${1}p"; }
targets_of() { tr ' ' '\n' <<<"$1" | sed -n 's/^-target=//p' | sort | paste -sd' ' -; }

# X1: all ten.
run x1 0 "$ACL" "$SELF" "${OTHERS[@]}"
expect "X1 succeeds with an empty state" '[[ $rc -eq 0 && ! -s $STATE ]]'
expect "X1 removes only the ACL from the state, once" '[[ $(state_rms) -eq 1 ]] && grep -qx "state rm ${ACL}" "$CALLS"'
expect "X1 never targets the ACL in a destroy" '! grep "^destroy" "$CALLS" | grep -q -- "-target=${ACL}"'
expect "X1 runs two destroys" '[[ $(destroys) -eq 2 ]]'
expect "X1 first destroy targets exactly the eight others" '[[ "$(targets_of "$(destroy_line 1)")" == "$(printf "%s\n" "${OTHERS[@]}" | sort | paste -sd" " -)" ]]'
expect "X1 second destroy targets exactly the apply identity" '[[ "$(targets_of "$(destroy_line 2)")" == "$SELF" ]]'
expect "X1 the state rm comes before the first destroy" '[[ "$(grep -n "^state rm" "$CALLS" | cut -d: -f1)" -lt "$(grep -n "^destroy" "$CALLS" | head -1 | cut -d: -f1)" ]]'

# X2: empty.
run x2 0
expect "X2 succeeds without state rm or destroy" '[[ $rc -eq 0 && $(state_rms) -eq 0 && $(destroys) -eq 0 ]]'

# X3: the first destroy fails.
run x3 1 "$ACL" "$SELF" "${OTHERS[@]}"
expect "X3 fails" '[[ $rc -ne 0 ]]'
expect "X3 does not destroy the apply identity" '[[ $(destroys) -eq 1 ]] && grep -qxF "$SELF" "$STATE"'

# X4: only the apply identity (rerun).
run x4 0 "$SELF"
expect "X4 succeeds with one destroy of the apply identity and no state rm" '[[ $rc -eq 0 && $(state_rms) -eq 0 && $(destroys) -eq 1 && "$(targets_of "$(destroy_line 1)")" == "$SELF" && ! -s $STATE ]]'

# X5: an unexpected address.
run x5 0 "$ACL" "$SELF" "${OTHERS[@]}" aws_ssm_parameter.other
expect "X5 fails without changing anything" '[[ $rc -ne 0 && $(state_rms) -eq 0 && $(destroys) -eq 0 && $(wc -l <"$STATE") -eq 11 ]]'

# X6: nothing terraform printed reaches the output.
run x6 0 "$ACL" "$SELF" "${OTHERS[@]}"
expect "X6 output has no terraform output" '[[ $rc -eq 0 && "$out" != *"$SECRET"* ]]'
run x6f 1 "$ACL" "$SELF" "${OTHERS[@]}"
expect "X6 output of a failing run has no terraform output" '[[ $rc -ne 0 && "$out" != *"$SECRET"* ]]'

# X7: the last destroy fails.
run x7 1 "$ACL" "$SELF"
expect "X7 fails and keeps the apply identity in the state" '[[ $rc -ne 0 ]] && grep -qxF "$SELF" "$STATE" && [[ $(state_rms) -eq 1 ]]'

# X8: a keyed module address only. It is not an empty state.
run x8 0 'module.m["k"].aws_ssm_parameter.p'
expect "X8 fails without changing anything" '[[ $rc -ne 0 && $(state_rms) -eq 0 && $(destroys) -eq 0 && $(wc -l <"$STATE") -eq 1 ]]'

# X9: an unexpected address is counted, not shown.
run x9 0 "$ACL" "$SELF" "${OTHERS[@]}" 'aws_ssm_parameter.x["internal-id-12345"]'
expect "X9 fails without changing anything" '[[ $rc -ne 0 && $(state_rms) -eq 0 && $(destroys) -eq 0 && $(wc -l <"$STATE") -eq 11 ]]'
expect "X9 does not show the unexpected address" '[[ "$out" != *internal-id-12345* ]]'
expect "X9 reports the count of unexpected lines" 'grep -q "unexpected: 1" <<<"$out"'

# X10: an unexpected line appears after phase 1.
leave='aws_ssm_parameter.late["internal-id-67890"]'
run x10 0 "$ACL" "$SELF" "${OTHERS[@]}"
leave=
expect "X10 fails and does not destroy the apply identity" '[[ $rc -ne 0 && $(destroys) -eq 1 ]] && grep -qxF "$SELF" "$STATE"'
expect "X10 does not show the unexpected line" '[[ "$out" != *internal-id-67890* ]]'

if [[ "$failures" -gt 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all tailscale-lolice-retire checks passed"
