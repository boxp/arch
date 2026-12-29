#!/usr/bin/env bash
# BOXP-1488: tests for ansible-apply-uv-lock-guard.sh and for the "Resolve apply targets"
# step of apply-ansible.yml. A fake gh serves the GitHub API answers.
# Expected results: examples of Obsidian Projects/arch-ansible-plan/spec.md section 8.2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$here/../.." && pwd)"
guard="$here/ansible-apply-uv-lock-guard.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
cat >"$tmp/bin/gh" <<'GH'
#!/usr/bin/env bash
[ "$1" = api ] || exit 2
echo "$2" >>"$FIX/calls"
case "$2" in
  "repos/o/r/compare/aaa...bbb") cat "$FIX/compare" ;;
  "repos/o/r/actions/workflows/apply-ansible.yml/runs?event=push&branch=main&per_page=100") cat "$FIX/runs" ;;
  *) echo "gh: Not Found (HTTP 404)" >&2; exit 1 ;;
esac
GH
chmod +x "$tmp/bin/gh"
export FIX="$tmp"

ALL='["shanghai-1","shanghai-2","shanghai-3","golyat-1","golyat-2","golyat-3","golyat-4"]'
WORKER='["golyat-1","golyat-2","golyat-3","golyat-4"]'
failures=0
total=0
expect() { # expect NAME EXPECTED ACTUAL
  total=$((total + 1))
  if [ "$2" = "$3" ]; then echo "ok   $1"; else
    echo "FAIL $1: expected [$2] got [$3]" >&2
    failures=$((failures + 1))
  fi
}

compare() { # compare STATUS FILE:STATUS[:PREVIOUS]...
  local status="$1"
  shift
  printf '%s\n' "$@" | jq -Rn --arg s "$status" \
    '{status: $s, files: [inputs | split(":") | {filename: .[0], status: .[1]} + (if .[2] then {previous_filename: .[2]} else {} end)]}' >"$tmp/compare"
}
runs() { # runs NUMBER:STATUS:CONCLUSION...
  printf '%s\n' "$@" | jq -Rn '{workflow_runs: [inputs | select(. != "") | split(":") |
    {run_number: (.[0] | tonumber), status: .[1], conclusion: (if .[2] == "" then null else .[2] end)}]}' >"$tmp/runs"
}
good() {
  compare ahead ansible/uv.lock:modified docs/a.md:added
  # 100 is this run, 101 was queued later; both are ignored.
  runs 101:queued: 100:in_progress: 99:completed:success 98:completed:success
}
verdict() {
  if (cd "$repo_root" && PATH="$tmp/bin:$PATH" GITHUB_REPOSITORY=o/r GITHUB_RUN_NUMBER="${1-100}" \
    BEFORE_SHA="${2-aaa}" AFTER_SHA=bbb "$guard") >"$tmp/out" 2>&1; then echo skip; else echo apply; fi
}

good
expect "uv.lock only, earlier applies succeeded" skip "$(verdict)"
compare ahead ansible/uv.lock:modified ansible/roles/user_management/tasks/main.yml:modified
expect "an earlier commit of the push changed a role" apply "$(verdict)"
compare ahead ansible/uv.lock:modified docs/x.yml:renamed:ansible/files/x.yml
expect "a file moved out of ansible/" apply "$(verdict)"
for s in removed added renamed; do
  compare ahead "ansible/uv.lock:$s"
  expect "uv.lock $s" apply "$(verdict)"
done
compare ahead docs/a.md:modified
expect "comparison does not contain uv.lock" apply "$(verdict)"
for s in diverged behind identical; do
  compare "$s" ansible/uv.lock:modified
  expect "comparison status $s" apply "$(verdict)"
done
mapfile -t many < <(printf 'docs/%s.md:modified\n' $(seq 299))
compare ahead ansible/uv.lock:modified "${many[@]}"
expect "300 files (list may be cut)" apply "$(verdict)"
compare ahead ansible/uv.lock:modified "${many[@]:1}"
expect "299 files" skip "$(verdict)"
echo '{}' >"$tmp/compare"
expect "comparison without files" apply "$(verdict)"
echo 'oops' >"$tmp/compare"
expect "comparison is not JSON" apply "$(verdict)"
rm "$tmp/compare"
expect "comparison unreadable" apply "$(verdict)"
good
expect "unknown before commit" apply "$(verdict 100 0000000000000000000000000000000000000000)"
expect "empty before commit" apply "$(verdict 100 "")"
expect "empty run number" apply "$(verdict "")"

for c in completed:cancelled completed:failure completed:timed_out completed:skipped in_progress: queued:; do
  good
  runs "99:$c" 98:completed:success
  expect "previous apply $c" apply "$(verdict)"
done
mapfile -t ten < <(printf '%s:completed:success\n' $(seq 99 -1 90))
good
runs "${ten[@]:0:9}" 90:completed:cancelled
expect "10th previous apply cancelled" apply "$(verdict)"
runs "${ten[@]}" 89:completed:failure
expect "11th previous apply failed" skip "$(verdict)"
runs 89:completed:failure "${ten[@]}"
expect "order of the list does not matter" skip "$(verdict)"
runs 100:in_progress:
expect "no previous apply" apply "$(verdict)"
echo '{}' >"$tmp/runs"
expect "run list without runs" apply "$(verdict)"
rm "$tmp/runs"
expect "run list unreadable" apply "$(verdict)"

# The step itself, as written in the workflow.
awk '/^      - name: Resolve apply targets$/ {s = 1; next}
  s && /^        run: \|$/ {r = 1; next}
  r && /^ {0,9}[^ ]/ {exit}
  r {sub(/^ {10}/, ""); print}' "$repo_root/.github/workflows/apply-ansible.yml" >"$tmp/step.sh"
step() { # step EVENT CHANGED_FILES [REQUESTED_NODES]
  : >"$tmp/output"
  : >"$tmp/calls"
  (cd "$repo_root" && PATH="$tmp/bin:$PATH" GITHUB_REPOSITORY=o/r GITHUB_RUN_NUMBER=100 BEFORE_SHA=aaa AFTER_SHA=bbb \
    GITHUB_OUTPUT="$tmp/output" GITHUB_STEP_SUMMARY="$tmp/summary" \
    EVENT_NAME="$1" CHANGED_FILES="$2" REQUESTED_NODES="${3-}" bash -e "$tmp/step.sh") >"$tmp/out" 2>&1 ||
    {
      echo "exit non-zero"; return
    }
  sed -n 's/^nodes=//p' "$tmp/output"
}
good
expect "step: uv.lock only" '[]' "$(step push "ansible/uv.lock docs/a.md")"
expect "step: uv.lock + pyproject" "$ALL" "$(step push "ansible/uv.lock ansible/pyproject.toml")"
expect "step: uv.lock + worker playbook" "$ALL" "$(step push "ansible/playbooks/worker-image.yml ansible/uv.lock")"
expect "step: worker playbook" "$WORKER" "$(step push "ansible/playbooks/worker-image.yml")"
expect "step: worker playbook asks no API" "" "$(cat "$tmp/calls")"
expect "step: docs only" '[]' "$(step push "docs/a.md")"
expect "step: empty list" "exit non-zero" "$(step push "")"
expect "step: manual run" '["golyat-4"]' "$(step workflow_dispatch "" golyat-4)"
runs 99:completed:cancelled
expect "step: previous apply cancelled" "$ALL" "$(step push "ansible/uv.lock")"
rm "$tmp/runs"
expect "step: API unreadable" "$ALL" "$(step push "ansible/uv.lock")"

echo "$((total - failures))/$total passed"
[ "$failures" -eq 0 ]
