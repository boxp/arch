#!/usr/bin/env bash
# BOXP-937: decide which paths a pull_request run changes, from the merge commit that the
# run checks (github.sha), not from the PR number. The changed-files API returns the PR's
# *current* diff on a re-run and stops at 3,000 files; the merge commit diff is fixed per
# run and has no limit. Spec: Obsidian Projects/arch-required-ci-migration/spec.md (2a).
#
# Run in a checkout of the merge commit with its parents (fetch-depth: 2).
# Inputs (environment):
#   EXPECTED_SHA   github.sha; HEAD must be this commit
#   GITHUB_OUTPUT  one line "<filter>=true|false" per filter is appended
# Fails (non-zero, no output) when HEAD is not EXPECTED_SHA, HEAD is not a merge commit
# with two parents, or git diff fails.
set -euo pipefail

: "${GITHUB_OUTPUT:?GITHUB_OUTPUT is required}"
: "${EXPECTED_SHA:?EXPECTED_SHA is required}"

head="$(git rev-parse --verify "HEAD^{commit}")"
if [[ "$head" != "$EXPECTED_SHA" ]]; then
  echo "::error::ci-changed-files: HEAD ${head} is not the run's commit ${EXPECTED_SHA}" >&2
  exit 2
fi
parents="$(git rev-list --parents -n 1 HEAD | wc -w)"
if [[ "$parents" -ne 3 ]]; then
  echo "::error::ci-changed-files: HEAD ${head} is not a merge commit of two parents (fetch-depth 2 is needed)" >&2
  exit 2
fi
base="$(git rev-parse --verify "HEAD^1^{commit}")"

# Filters: git pathspecs with glob magic ("**" crosses directories, "*" does not).
declare -A filters=(
  ["update-aqua-checksums"]="aqua/** .github/workflows/test.yaml .github/workflows/wc-update-aqua-checksums.yaml"
  ["renovate-config-validator"]="renovate.json5 .github/workflows/test.yaml .github/workflows/wc-renovate-config-validator.yaml"
  ["conftest-verify"]="**/*.rego aqua/imports/conftest.yaml .github/workflows/wc-conftest-verify.yaml .github/workflows/test.yaml"
  ["opa-fmt"]="**/*.rego .github/workflows/wc-opa-fmt.yaml .github/workflows/test.yaml aqua/imports/opa.yaml"
  ["ghalint"]=".github/workflows/* aqua/imports/ghalint.yaml"
  ["test-ansible"]="ansible/** .github/workflows/test-ansible.yml .github/workflows/test.yaml"
  # Lean models of the Task Board runner: proofs and generated sequences.
  ["lock-model"]="tests/codex-workspace/lock-model/** tests/codex-workspace/gate-budget-model/** tests/codex-workspace/wait-model/** .github/workflows/test-task-board-lock-model.yml .github/workflows/wc-path-filter.yaml .github/workflows/test.yaml .github/scripts/ci-changed-files.sh"
  # Replay of the generated sequences against the runner.
  ["model-replay"]="tests/codex-workspace/lock-model/** tests/codex-workspace/gate-budget-model/** tests/codex-workspace/wait-model/** tests/codex-workspace/task-board-lock-trace-test.bb tests/codex-workspace/task-board-gate-budget-trace-test.bb tests/codex-workspace/task-board-wait-trace-test.bb docker/codex-workspace/task-board/** .github/workflows/test-task-board-lock-model.yml .github/workflows/wc-path-filter.yaml .github/workflows/test.yaml .github/scripts/ci-changed-files.sh"
  # BOXP-763: Hermes Agent candidate image and the lolice notify lab.
  ["hermes-agent-candidate"]="docker/hermes-agent/** .github/workflows/test-hermes-agent-candidate.yml"
  # Files that define what the privileged jobs run (ci-trust-decision.sh).
  ["ci-definition"]=".github/workflows/** .github/scripts/** .github/actions/** tfaction-root.yaml aqua/aqua-policy.yaml aqua/registry.yaml"
  # A change that needs a terraform plan (tfaction targets).
  ["terraform"]="terraform/**"
)

changed() {
  local -a specs=()
  local p out
  for p in $1; do specs+=(":(glob)${p}"); done
  # Not called in a condition, so that a git failure stops the script.
  if ! out="$(git diff --no-renames --name-only "$base" "$head" -- "${specs[@]}")"; then
    echo "::error::ci-changed-files: git diff failed" >&2
    exit 2
  fi
  if [[ -n "$out" ]]; then echo true; else echo false; fi
}

set -f
total="$(git diff --no-renames --name-only "$base" "$head" | wc -l)"
results=()
for name in "${!filters[@]}"; do
  value="$(changed "${filters[$name]}")"
  results+=("${name}=${value}")
done
set +f

printf '%s\n' "${results[@]}" >>"$GITHUB_OUTPUT"
echo "merge commit ${head} (base ${base}): ${total} changed paths"
printf '%s\n' "${results[@]}" | sort
