#!/usr/bin/env bash
# Tests the guard that stops PR plans for a paused target (BOXP-937 TD-04 / CD-10).
# Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 8, rules R11/R12, examples G1-G5), not from the implementation.
# Usage: .github/scripts/test-plan-paused-target-guard.sh [path/to/wc-plan-private.yaml]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workflow="${1:-${script_dir}/../workflows/wc-plan-private.yaml}"
failures=0

# The first step of the job `plan` (the lines from the first `      - ` to the next one).
first_step="$(awk '/^    steps:/ {on = 1; next} on && /^      - / {n++} on && n == 1 {print} on && n > 1 {exit}' "$workflow")"
# G5: the first step is the guard.
if grep -q 'name: Stop the plan of a paused target' <<<"$first_step"; then
  echo "ok: G5 the first step is the paused-target guard"
else
  echo "FAIL: G5 the first step of the job plan is not the paused-target guard"
  failures=$((failures + 1))
fi

# The run block of the first step (indented 10 spaces under `run: |`).
run_block="$(awk '/^        run: \|/ {on = 1; next} on && /^ {10}/ {sub(/^ {10}/, ""); print; next} on {exit}' <<<"$first_step")"
if [[ -z "$run_block" ]]; then
  echo "FAIL: no run block in the first step"
  echo "$((failures + 1)) failure(s)"
  exit 1
fi

check() {
  local label="$1" target="$2" want="$3" out rc
  set +e
  out="$(TFACTION_TARGET="$target" bash -c "$run_block" 2>&1)"
  rc=$?
  set -e
  if [[ "$want" == fail ]]; then
    if [[ "$rc" -ne 0 && "$out" == *BOXP-937* ]]; then
      echo "ok: ${label} (${target:-<empty>}) fails"
    else
      echo "FAIL: ${label} (${target:-<empty>}) expected failure mentioning BOXP-937, got rc=${rc}: ${out}"
      failures=$((failures + 1))
    fi
  else
    if [[ "$rc" -eq 0 ]]; then
      echo "ok: ${label} (${target:-<empty>}) passes"
    else
      echo "FAIL: ${label} (${target:-<empty>}) expected success, got rc=${rc}: ${out}"
      failures=$((failures + 1))
    fi
  fi
}

check G1 terraform/tailscale/lolice fail
check G2 terraform/cloudflare/b0xp.io/argocd pass
check G3 terraform/tailscale/lolice2 pass
check G4 "" pass

if [[ "$failures" -gt 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all paused-target guard checks passed"
