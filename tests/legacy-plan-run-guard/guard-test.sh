#!/usr/bin/env bash
# guard.sh against fixture workflow_run payloads with a fake gh (spec section 12, G4).
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
# Fake gh: records calls; returns fixtures for the lookup and artifact list.
cat >"$tmp/bin/gh" <<'FAKE'
#!/usr/bin/env bash
echo "$*" >>"$FAKE_GH_LOG"
case "$*" in
  *"/commits/"*"/pulls"*) printf '%s' "${FAKE_PULL_BASES:-}" ;;
  *"/artifacts"*) printf '%s' "${FAKE_ARTIFACTS:-}" ;;
  *"/cancel"*) exit "${FAKE_CANCEL_EXIT:-0}" ;;
esac
FAKE
chmod +x "$tmp/bin/gh"
export PATH="$tmp/bin:$PATH" GITHUB_REPOSITORY=boxp/arch FAKE_GH_LOG="$tmp/gh.log"
fail=0

payload() { # action event created_at base(or empty)
  local prs='[]'
  [[ -n "$4" ]] && prs="[{\"base\":{\"ref\":\"$4\"}}]"
  cat >"$tmp/ev.json" <<JSON
{"action":"$1","workflow_run":{"id":42,"name":"test","event":"$2","created_at":"$3",
 "run_started_at":"2026-12-10T00:00:00Z","head_sha":"abc","run_attempt":2,"pull_requests":$prs}}
JSON
}

run_case() { # id want_exit want_cancel(yes/no)
  local id=$1 want_exit=$2 want_cancel=$3 code=0 cancelled=no
  : >"$FAKE_GH_LOG"
  GITHUB_EVENT_PATH="$tmp/ev.json" "$root/.github/scripts/legacy-plan-run-guard/guard.sh" >"$tmp/out" 2>&1 || code=$?
  grep -q '/cancel' "$FAKE_GH_LOG" && cancelled=yes
  if [[ "$code" == "$want_exit" && "$cancelled" == "$want_cancel" ]]; then
    echo "ok   $id"
  else
    echo "FAIL $id: exit=$code cancel=$cancelled"
    cat "$tmp/out"
    fail=1
  fi
}

payload requested pull_request 2026-12-01T00:00:00Z main
run_case "G-a pre-cutoff re-run requested -> cancel" 0 yes
payload in_progress pull_request 2026-12-10T00:00:00Z old-branch
run_case "G-b non-main base in_progress -> cancel" 0 yes
payload requested pull_request 2026-12-10T00:00:00Z main
run_case "G-c post-cutoff main -> no cancel" 0 no
payload requested pull_request 2026-12-10T00:00:00Z ""
FAKE_PULL_BASES=main run_case "G-d lookup by head SHA finds main -> no cancel" 0 no
FAKE_PULL_BASES="" run_case "G-e base unknown -> cancel" 0 yes
payload requested pull_request 2026-12-01T00:00:00Z main
FAKE_CANCEL_EXIT=1 run_case "G-f cancel refused -> warn only" 0 yes
payload completed pull_request 2026-12-01T00:00:00Z main
FAKE_ARTIFACTS=$'1\tterraform_plan_json_x\n' run_case "G-g completed with new plan artifacts -> fail" 1 no
FAKE_ARTIFACTS="" run_case "G-h completed without new plan artifacts -> pass" 0 no
payload completed push 2026-12-01T00:00:00Z ""
run_case "G-i non-PR event -> allow" 0 no

exit "$fail"
