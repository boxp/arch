#!/usr/bin/env bash
# BOXP-1488: may this push skip the production apply because only ansible/uv.lock changed?
#
# Prints the reason. Exit 0 = confirmed, skip. Anything else = not confirmed, apply as before.
#
#   1. The comparison of the whole push (BEFORE_SHA...AFTER_SHA) shows that uv.lock was modified
#      and that it is the only Ansible-side change.
#   2. The last 10 Apply Ansible runs started by earlier pushes all succeeded. A queued run is
#      cancelled by GitHub when a newer push arrives, and until now the apply of a uv.lock push
#      also brought in what that cancelled run (or a failed one) had left out.
#
# Spec: Obsidian Projects/arch-ansible-plan/spec.md section 8.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${GITHUB_REPOSITORY:?}"
run_number="${GITHUB_RUN_NUMBER:?}"
before="${BEFORE_SHA:?}"
after="${AFTER_SHA:?}"
history=10

keep() {
  echo "uv.lock-only skip not used: $1"
  exit 1
}

comparison="$(gh api "repos/$repo/compare/$before...$after")" || keep "cannot read the comparison of this push"
# The API returns at most 300 files, so a list of 300 may be cut.
files="$(jq -er '
  select(.status == "ahead" and (.files | length) < 300)
  | select(any(.files[]; .filename == "ansible/uv.lock" and .status == "modified"))
  | .files[] | .filename, (.previous_filename // empty)' <<<"$comparison")" ||
  keep "the comparison of this push is incomplete or does not show a modified uv.lock"
[ "$("$here/ansible-apply-targets.sh" --skip-uv-lock-only - <<<"$files")" = '[]' ] ||
  keep "this push has other Ansible-side changes"

runs="$(gh api "repos/$repo/actions/workflows/apply-ansible.yml/runs?event=push&branch=main&per_page=100")" ||
  keep "cannot read earlier Apply Ansible runs"
jq -e --argjson current "$run_number" --argjson history "$history" '
  [.workflow_runs[] | select(.run_number < $current)] | sort_by(-.run_number) | .[:$history]
  | length > 0 and all(.[]; .status == "completed" and .conclusion == "success")' <<<"$runs" >/dev/null ||
  keep "one of the last $history Apply Ansible runs from a push did not succeed, or there is none"

echo "uv.lock-only skip: ansible/uv.lock is the only Ansible-side change and the last $history applies from a push succeeded"
