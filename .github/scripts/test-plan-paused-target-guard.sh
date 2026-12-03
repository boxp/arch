#!/usr/bin/env bash
# Tests the guards that stop every Terraform plan that would upload the public plan
# artifacts (tfplan.json / tfplan.binary) (BOXP-978, extends BOXP-937 TD-04).
# Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 9, rules R13/R14, examples H1-H6), not from the implementation.
# Usage: .github/scripts/test-plan-paused-target-guard.sh [path/to/wc-plan.yaml] [path/to/schedule-detect-drifts.yaml]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
plan_workflow="${1:-${script_dir}/../workflows/wc-plan.yaml}"
drift_workflow="${2:-${script_dir}/../workflows/schedule-detect-drifts.yaml}"
failures=0
guard_name='name: Stop the plan that uploads public plan artifacts'

# The first step of a job (the lines from the first `      - ` after the job's
# `    steps:` to the next step).
first_step() {
  local workflow="$1" job="$2"
  awk -v job="  ${job}:" '
    $0 == job {in_job = 1; next}
    in_job && /^  [A-Za-z0-9_-]+:$/ {exit}
    in_job && /^    steps:/ {on = 1; next}
    on && /^      - / {n++}
    on && n == 1 {print}
    on && n > 1 {exit}
  ' "$workflow"
}

# The run block of a step (indented 10 spaces under `run: |`).
run_block_of() {
  awk '/^        run: \|/ {on = 1; next} on && /^ {10}/ {sub(/^ {10}/, ""); print; next} on {exit}' <<<"$1"
}

check_first_step() {
  local label="$1" step="$2"
  if grep -qF "$guard_name" <<<"$step"; then
    echo "ok: ${label} the first step is the plan-artifact guard"
  else
    echo "FAIL: ${label} the first step is not the plan-artifact guard"
    failures=$((failures + 1))
  fi
}

check_fails() {
  local label="$1" run_block="$2" target="$3" out rc
  if [[ -z "$run_block" ]]; then
    echo "FAIL: ${label} no run block in the first step"
    failures=$((failures + 1))
    return
  fi
  set +e
  out="$(TFACTION_TARGET="$target" bash -c "$run_block" 2>&1)"
  rc=$?
  set -e
  if [[ "$rc" -ne 0 && "$out" == *BOXP-978* ]]; then
    echo "ok: ${label} (${target:-<empty>}) fails"
  else
    echo "FAIL: ${label} (${target:-<empty>}) expected failure mentioning BOXP-978, got rc=${rc}: ${out}"
    failures=$((failures + 1))
  fi
}

plan_step="$(first_step "$plan_workflow" plan)"
check_first_step H5 "$plan_step"
plan_run="$(run_block_of "$plan_step")"
check_fails H1 "$plan_run" terraform/tailscale/lolice
check_fails H2 "$plan_run" terraform/cloudflare/b0xp.io/argocd
check_fails H3 "$plan_run" terraform/aws/forgejo-trial
check_fails H4 "$plan_run" ""

drift_step="$(first_step "$drift_workflow" detect-drift)"
check_first_step H6 "$drift_step"
drift_run="$(run_block_of "$drift_step")"
check_fails H6 "$drift_run" terraform/aws/aws-cost-snapshot
check_fails H6 "$drift_run" ""

if [[ "$failures" -gt 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all plan-artifact guard checks passed"
