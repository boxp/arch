#!/usr/bin/env bash
# Tests that the normal apply job of apply.yaml runs no privileged Terraform step for a
# target with skip_terraform (BOXP-937 PR-A, gate codex review P1).
# The rule comes from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 7, rule R9), not from the implementation:
#   R9: in the job `apply`, the steps that take cloud credentials or run Terraform
#       (aws-actions/configure-aws-credentials, google-github-actions/auth, tfaction
#       terraform-init and tfaction apply) run only when
#       `matrix.target.skip_terraform != true`. tfaction v2.3.5 terraform-init does not
#       read skip_terraform itself, so without the gate a skip-labeled push (PR-B) would
#       run an init with the apply role before the one-shot job's R0 check.
# Usage: .github/scripts/test-apply-skip-terraform-gate.sh [path/to/apply.yaml]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workflow="${1:-${script_dir}/../workflows/apply.yaml}"
gate='matrix.target.skip_terraform != true'

# The job `apply`: from `  apply:` to the next job key.
block="$(awk '/^  apply:[[:space:]]*$/ {on = 1; next} on && /^  [a-z0-9-]+:[[:space:]]*$/ {on = 0} on {print}' "$workflow")"
if [[ -z "$block" ]]; then
  echo "FAIL: no job apply in ${workflow}"
  exit 1
fi

# One record per step (a step starts with `      - ` under `steps:`), joined by \x1f.
steps="$(awk '/^    steps:/ {on = 1; next} on && /^    [a-z]/ {on = 0} on && /^      - / {if (s != "") print s; s = $0; next} on {s = s "\x1f" $0} END {if (s != "") print s}' <<<"$block")"

failures=0
check() {
  local label="$1" pattern="$2" found=0 step cond
  while IFS= read -r step; do
    if grep -qE "$pattern" <<<"${step//$'\x1f'/$'\n'}"; then
      found=$((found + 1))
      cond="$(tr '\037' '\n' <<<"$step" | awk '/^        if:/ {sub(/^        if:[[:space:]]*/, ""); print}')"
      if [[ "$cond" != *"$gate"* ]]; then
        echo "FAIL: R9 ${label}: the step runs without '${gate}' (if: '${cond}')"
        failures=$((failures + 1))
      else
        echo "ok: R9 ${label}"
      fi
    fi
  done <<<"$steps"
  if [[ "$found" -eq 0 ]]; then
    echo "FAIL: R9 ${label}: no such step in the job apply"
    failures=$((failures + 1))
  fi
}

check "K1 AWS credentials" 'uses: aws-actions/configure-aws-credentials@'
check "K2 Google Cloud auth" 'uses: google-github-actions/auth@'
check "K3 terraform-init" 'action: terraform-init[[:space:]]*$'
check "K4 apply" 'action: apply[[:space:]]*$'

if [[ "$failures" -gt 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all R9 checks passed"
