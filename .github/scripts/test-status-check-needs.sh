#!/usr/bin/env bash
# Tests for the aggregation of the required check status-check in test.yaml (BOXP-937).
# The rules come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
# section 4a, rules S1-S2), not from the implementation:
#   S1: status-check needs every job of test.yaml except status-check itself,
#       enable-auto-merge (it needs status-check) and renovate-auto-merge-hold (a check
#       that is not required by design).
#   S2: status-check fails when a needed job failed or was cancelled (a job that exceeds
#       timeout-minutes is cancelled, and failure() does not see it).
# Usage: .github/scripts/test-status-check-needs.sh [path/to/test.yaml]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workflow="${1:-${script_dir}/../workflows/test.yaml}"
excluded=(status-check enable-auto-merge renovate-auto-merge-hold)

# The jobs are the keys indented by two spaces under `jobs:`.
mapfile -t jobs < <(awk '/^jobs:/ {in_jobs = 1; next} in_jobs && /^[^ #]/ {in_jobs = 0} in_jobs && /^  [a-z0-9-]+:[[:space:]]*$/ {sub(/^  /, ""); sub(/:.*/, ""); print}' "$workflow")

# The status-check block: from `  status-check:` to the next job key.
block="$(awk '/^  status-check:[[:space:]]*$/ {on = 1; next} on && /^  [a-z0-9-]+:[[:space:]]*$/ {on = 0} on {print}' "$workflow")"
mapfile -t needs < <(awk '/^    needs:/ {on = 1; next} on && /^      - / {sub(/^      - /, ""); sub(/[[:space:]]*(#.*)?$/, ""); print; next} on {on = 0}' <<<"$block")
condition="$(awk '/^    if:/ {sub(/^    if:[[:space:]]*/, ""); print}' <<<"$block")"

failures=0
if [[ ${#jobs[@]} -lt 2 ]]; then
  echo "FAIL: no jobs found in ${workflow}"
  exit 1
fi

for job in "${jobs[@]}"; do
  skip=false
  for e in "${excluded[@]}"; do
    [[ "$job" == "$e" ]] && skip=true
  done
  "$skip" && continue
  found=false
  for need in "${needs[@]}"; do
    [[ "$need" == "$job" ]] && found=true
  done
  if ! "$found"; then
    echo "FAIL: S1: status-check does not need the job ${job}"
    failures=$((failures + 1))
  fi
done

for need in "${needs[@]}"; do
  for e in "${excluded[@]}"; do
    if [[ "$need" == "$e" ]]; then
      echo "FAIL: S1: status-check must not need ${need}"
      failures=$((failures + 1))
    fi
  done
done

if ! grep -q 'failure()' <<<"$condition"; then
  echo "FAIL: S2: the condition '${condition}' does not fail on a failed job"
  failures=$((failures + 1))
fi
if ! grep -q "contains(needs\.\*\.result, 'cancelled')" <<<"$condition"; then
  echo "FAIL: S2: the condition '${condition}' does not fail on every cancelled job"
  failures=$((failures + 1))
fi

if [[ "$failures" -ne 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "ok: status-check needs ${#needs[@]} jobs and fails on failure or cancellation"
