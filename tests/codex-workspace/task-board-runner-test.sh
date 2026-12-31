#!/usr/bin/env bash
set -euo pipefail

# CI and local images may pin the real Claude executable. Tests must always use
# their temporary fake unless a test deliberately supplies a pinned fake path.
unset CODEX_TASK_BOARD_CLAUDE_BIN
unset CODEX_TASK_BOARD_FABLE_MODEL
unset CODEX_TASK_BOARD_FABLE_AGENT
unset CODEX_TASK_BOARD_FABLE_EXTRA_ARGS
export CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=off

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

# BOXP-1135 (spec codex-workspace-cleanup §4): every mktemp below goes under one
# parent directory that is removed when this script ends (pass, fail or
# interrupt), so the fixture repositories the cases create are not left behind.
# CODEX_TEST_KEEP_TMP=1 keeps it for investigating a failure.
TEST_TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/task-board-runner-test.XXXXXX")"
cleanup_test_tmp_root() {
  if [[ "${CODEX_TEST_KEEP_TMP:-}" == 1 ]]; then
    echo "kept test temporary directory: ${TEST_TMP_ROOT}" >&2
    return 0
  fi
  chmod -R u+rwX "${TEST_TMP_ROOT}" 2>/dev/null || true
  rm -rf "${TEST_TMP_ROOT}" 2>/dev/null || true
}
trap cleanup_test_tmp_root EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
export TMPDIR="${TEST_TMP_ROOT}"

RUNNER="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_runner.bb"
HELPER="${ROOT_DIR}/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
export TASK_BOARD_DELEGATION_HELPER="${ROOT_DIR}/docker/codex-workspace/task-board/delegate.py"
# BOXP-604: the existing delegation cases describe the required contract; the
# optional mode (the default since BOXP-611) has its own case and sets it explicitly.
export CODEX_TASK_BOARD_DELEGATION_MODE=required
# BOXP-826: the worker helpers the runner checks for the own-ticket refusal.
# The shipped Hermes helper is guarded; one case points this at an unguarded one.
export CODEX_TASK_BOARD_WORKER_HELPERS="${HELPER}"

root_guard_test() {
  local t bin before after cmd mode
  t="$(mktemp -d)"
  bin="$t/bin"
  mkdir -p "$bin" "$t/vault/Boards" "$t/vault/Tickets" "$t/tmp"
  cat >"$bin/id" <<'FAKE'
#!/bin/sh
printf '%s\n' "${FAKE_UID_VALUE:-0}"
FAKE
  chmod +x "$bin/id"
  cat >"$t/vault/Boards/Task Board.md" <<'BOARD'
# Task Board

## Backlog

- [ ] [[Tickets/BOXP-1|BOXP-1: Test]] #ticket status::backlog priority::medium

## Ready

## In Progress

## Blocked

## Done
BOARD
  cat >"$t/vault/Tickets/BOXP-1.md" <<'TICKET'
---
id: BOXP-1
type: task
status: backlog
priority: medium
---

# BOXP-1: Test

## Notes
TICKET
  before="$(cd "$t/vault" && find . -type f -print0 | sort -z | xargs -0 sha256sum)"
  for cmd in create update append-note request-codex delete reconcile-done; do
    for mode in normal dry; do
      local extra=()
      [[ "$mode" == dry ]] && extra=(--dry-run)
      if PATH="$bin:$PATH" bb -Djava.io.tmpdir="$t/tmp" "$HELPER" "$cmd" BOXP-1 --vault "$t/vault" "${extra[@]}" >"$t/out" 2>"$t/err"; then
        echo "root $cmd $mode unexpectedly succeeded" >&2
        return 1
      fi
      grep -Fq 'kubectl -n hermes-agent exec deploy/hermes-agent -c hermes-agent -- /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb <command> ...' "$t/err"
      [[ ! -e "$t/tmp/task-board-locks" ]]
    done
  done
  PATH="$bin:$PATH" bb -Djava.io.tmpdir="$t/tmp" "$HELPER" list --vault "$t/vault" >/dev/null
  PATH="$bin:$PATH" bb -Djava.io.tmpdir="$t/tmp" "$HELPER" show BOXP-1 --vault "$t/vault" >/dev/null
  [[ ! -e "$t/tmp/task-board-locks" ]]
  after="$(cd "$t/vault" && find . -type f -print0 | sort -z | xargs -0 sha256sum)"
  [[ "$before" == "$after" ]]
  FAKE_UID_VALUE=1000 PATH="$bin:$PATH" bb -Djava.io.tmpdir="$t/tmp" "$HELPER" append-note BOXP-1 --vault "$t/vault" --source test --note 'non-root write' >/dev/null
  grep -Fq 'non-root write' "$t/vault/Tickets/BOXP-1.md"
  rm -rf "$t"
}

fail() {
  echo "error: $*" >&2
  exit 1
}

assert_file_contains() {
  local file="$1"
  local pattern="$2"
  grep -Eq -- "$pattern" "$file" || fail "expected ${file} to match ${pattern}"
}

assert_file_not_contains() {
  local file="$1"
  local pattern="$2"
  if grep -Eq -- "$pattern" "$file"; then
    fail "expected ${file} not to match ${pattern}"
  fi
}

assert_run_summary_contains() {
  local state="$1"
  local ticket="$2"
  local pattern="$3"
  local summary
  summary="$(find "${state}/runs/${ticket}" -name summary.edn -print | sort | tail -n 1)"
  [[ -n "${summary}" ]] || fail "expected summary for ${ticket}"
  assert_file_contains "${summary}" "${pattern}"
}

make_fake_codex() {
  local bin_dir="$1"
  cat >"${bin_dir}/codex" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

last_message=""
json=false
if [[ -n "${CODEX_FAKE_ARG_LINES:-}" ]]; then printf '%s\n' "$@" >"${CODEX_FAKE_ARG_LINES}"; fi
if [[ -n "${CODEX_FAKE_ARG_LOG:-}" ]]; then
  printf '%s\n' "$*" >>"${CODEX_FAKE_ARG_LOG}"
fi
while [[ $# -gt 0 ]]; do
  case "$1" in
    --json)
      json=true
      shift
      ;;
    --output-last-message)
      last_message="$2"
      shift 2
      ;;
    *)
      shift
      ;;
  esac
done

prompt="$(mktemp)"
cat >"${prompt}"
ticket="$(sed -n 's/^Ticket: //p' "${prompt}" | head -n 1)"
if [[ -n "${CODEX_FAKE_PROMPT_LOG:-}" ]]; then
  cat "${prompt}" >>"${CODEX_FAKE_PROMPT_LOG}"
fi
if grep -q 'Delegation contract:' "${prompt}"; then
  python3 "${TASK_BOARD_DELEGATION_HELPER}" exempt small-task
fi
mkdir -p "$(dirname "${last_message}")"
if grep -q '^CODEX_REVIEW_GATE$' "${prompt}"; then
  printf '%s\n' "${CODEX_FAKE_REVIEW_MESSAGE:-CODEX_REVIEW_RESULT: clean}" >"${last_message}"
  # BOXP-943: name every earlier finding Hn of the prompt exactly once, like a real reviewer.
  if [[ "${CODEX_FAKE_REVIEW_PRIOR_FROM_PROMPT:-0}" == 1 ]]; then
    prior_n="$(sed -n 's/.*earlier finding Hn (H1 to H\([0-9][0-9]*\)).*/\1/p' "${prompt}" | head -n 1)"
    # Seventh/eighteenth re-review: with earlier reviews (even with 0 findings) every finding carries a tag.
    if [[ "${prior_n:-0}" -gt 0 ]] || grep -q "There is no earlier finding" "${prompt}"; then
      sed -i "s/^\(CODEX_REVIEW_FINDING: [^|]*| [^|]*| \)/\1[new:unknown] /" "${last_message}"
    fi
    for ((prior_i = 1; prior_i <= ${prior_n:-0}; prior_i++)); do
      printf 'CODEX_REVIEW_PRIOR: H%s | unverifiable | not checked by the fake\n' "${prior_i}" >>"${last_message}"
    done
  fi
  if [[ "${json}" == true && "${CODEX_FAKE_REVIEW_NO_JSON:-0}" != 1 ]]; then
    printf '%s\n' '{"type":"thread.started","thread_id":"fake-review-thread"}' '{"type":"turn.completed","usage":{"input_tokens":120,"cached_input_tokens":20,"output_tokens":30,"reasoning_output_tokens":5}}'
  fi
  rm -f "${prompt}"
  exit 0
fi
if [[ -n "${CODEX_FAKE_START_LOG:-}" ]]; then
  printf '%s %s\n' "${ticket}" "$(date +%s)" >>"${CODEX_FAKE_START_LOG}"
fi
if [[ -n "${CODEX_FAKE_LOCK_SNAPSHOT:-}" && -n "${CODEX_FAKE_LOCK_FILE:-}" ]]; then
  cp "${CODEX_FAKE_LOCK_FILE}" "${CODEX_FAKE_LOCK_SNAPSHOT}"
fi
if [[ -n "${CODEX_FAKE_TODO_VAULT:-}" ]]; then
  rev="$(bb "${CODEX_FAKE_TODO_MODULE}" status "${ticket}" --vault "${CODEX_FAKE_TODO_VAULT}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  bb "${CODEX_FAKE_TODO_MODULE}" ack "${ticket}" --vault "${CODEX_FAKE_TODO_VAULT}" --rev "${rev}" >/dev/null
  bb "${CODEX_FAKE_TODO_MODULE}" done "${ticket}" TD-01 --vault "${CODEX_FAKE_TODO_VAULT}" --evidence test >/dev/null
fi
# BOXP-826: the agent process itself acts on the vault during its run.
if [[ -n "${CODEX_FAKE_HOOK:-}" ]]; then bash -c "${CODEX_FAKE_HOOK}"; fi
sleep "${CODEX_FAKE_SLEEP:-0}"
printf '%s\n' "${CODEX_FAKE_MESSAGE:-TASK_BOARD_RESULT: done}" >"${last_message}"
rm -f "${prompt}"
exit "${CODEX_FAKE_EXIT:-0}"
EOF
  chmod +x "${bin_dir}/codex"
}

make_fake_claude() {
  local bin_dir="$1"
  cat >"${bin_dir}/claude" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

if [[ "${CLAUDE_FAKE_IGNORES_TERM:-false}" == true ]]; then
  trap '' TERM
fi
if [[ -n "${CLAUDE_FAKE_ARG_LOG:-}" ]]; then
  printf '%s\n' "$*" >>"${CLAUDE_FAKE_ARG_LOG}"
fi
if [[ -n "${CLAUDE_FAKE_EXECUTABLE_LOG:-}" ]]; then
  printf '%s\n' "$0" >>"${CLAUDE_FAKE_EXECUTABLE_LOG}"
fi

prompt="$(cat)"
if [[ "${prompt}" == *'Delegation contract:'* ]]; then
  case "${TEST_DELEGATION_MODE:-exempt}" in
    run) printf 'test subtask' | python3 "${TASK_BOARD_DELEGATION_HELPER}" run >&2 || true ;;
    missing) ;;
    *) python3 "${TASK_BOARD_DELEGATION_HELPER}" exempt small-task ;;
  esac
fi
ticket="$(printf '%s\n' "${prompt}" | sed -n 's/^Ticket: //p' | head -n 1)"
if [[ -n "${CLAUDE_FAKE_ARG_LOG_DIR:-}" ]]; then
  mkdir -p "${CLAUDE_FAKE_ARG_LOG_DIR}"
  printf '%s\n' "$*" >"${CLAUDE_FAKE_ARG_LOG_DIR}/${ticket}.log"
fi
if [[ -n "${CLAUDE_FAKE_PROMPT_LOG:-}" ]]; then
  printf '%s\n' "${prompt}" >>"${CLAUDE_FAKE_PROMPT_LOG}"
fi
if [[ -n "${CLAUDE_FAKE_START_LOG:-}" ]]; then
  printf '%s %s\n' "${ticket}" "$(date +%s)" >>"${CLAUDE_FAKE_START_LOG}"
fi
if [[ -n "${CLAUDE_FAKE_PROGRESS_FILE:-}" ]]; then
  for _ in $(seq 1 "${CLAUDE_FAKE_PROGRESS_COUNT:-1}"); do
    sleep "${CLAUDE_FAKE_PROGRESS_INTERVAL:-0}"
    printf '%s\n' 'fake agent progress' >>"${CLAUDE_FAKE_PROGRESS_FILE}"
  done
fi
if [[ -n "${CLAUDE_FAKE_CHILD_PID_FILE:-}" ]]; then
  if [[ "${CLAUDE_FAKE_CHILD_IGNORES_TERM:-false}" == true ]]; then
    (trap '' TERM; sleep "${CLAUDE_FAKE_CHILD_SLEEP:-30}") &
  else
    sleep "${CLAUDE_FAKE_CHILD_SLEEP:-30}" &
  fi
  printf '%s\n' "$!" >"${CLAUDE_FAKE_CHILD_PID_FILE}"
  wait "$!"
fi
sleep "${CLAUDE_FAKE_SLEEP:-0}"
if [[ "${CLAUDE_FAKE_STREAM_JSON:-false}" == true ]]; then
  if [[ -n "${CLAUDE_FAKE_STREAM_PROGRESS_COUNT:-}" ]]; then
    for _ in $(seq 1 "${CLAUDE_FAKE_STREAM_PROGRESS_COUNT}"); do
      sleep "${CLAUDE_FAKE_STREAM_PROGRESS_INTERVAL:-0}"
      printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"streaming progress"}]}}'
    done
  fi
  printf '%s\n' '  {"type":"rate_limit_event","rate_limit_info":{"status":"allowed","secretField":"SECRET_RATE_LIMIT","unifiedWindows":{"five_hour":{"utilization":0.2,"note":"SECRET_WINDOW"}}},"session_id":"secret","uuid":"secret-uuid"}'
  sleep "${CLAUDE_FAKE_STREAM_DELAY:-0}"
  printf '%s\n' '   {"type":"assistant","message":{"content":[{"type":"tool_use","id":"tool-0","name":"Bash","input":{"command":"SECRET_WS_INPUT"}}]}}'
  printf '%s\n' '{"type":"assistant","session_id":"secret","uuid":"secret-uuid","message":{"content":[{"type":"text","text":"working","citations":"SECRET_TEXT_EXTRA"},{"type":"tool_use","id":"tool-1","name":"Bash","input":{"command":"SECRET_TOOL_INPUT"}}]}}' '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool-1","content":"SECRET_TOOL_OUTPUT"}]},"tool_use_result":"SECRET_TOOL_OUTPUT"}' '{"type":"result","result":"TASK_BOARD_RESULT: done"}'
else
  printf '%s\n' "${CLAUDE_FAKE_MESSAGE:-TASK_BOARD_RESULT: done}"
fi
exit "${CLAUDE_FAKE_EXIT:-0}"
EOF
  chmod +x "${bin_dir}/claude"
}

make_fake_curl() {
  # BOXP-405: stands in for the Grafana datasource proxy read. Serves
  # CURL_FAKE_RESPONSE_FILE, or fails with CURL_FAKE_EXIT; logs its arguments.
  local bin_dir="$1"
  cat >"${bin_dir}/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ -n "${CURL_FAKE_ARG_LOG:-}" ]]; then
  printf '%s\n' "$*" >>"${CURL_FAKE_ARG_LOG}"
fi
if [[ "${CURL_FAKE_EXIT:-0}" != 0 ]]; then
  echo "curl: (${CURL_FAKE_EXIT}) fake failure" >&2
  exit "${CURL_FAKE_EXIT}"
fi
cat "${CURL_FAKE_RESPONSE_FILE}"
EOF
  chmod +x "${bin_dir}/curl"
}

make_fake_gh() {
  local bin_dir="$1"
  cat >"${bin_dir}/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

if [[ "${GH_FAKE_FAIL:-false}" == true ]]; then
  echo "${GH_FAKE_FAIL_TEXT:-gh api failed: token=super-secret-token}" >&2
  exit 1
fi

if [[ "$1 $2" == "pr view" && "$*" == *"--json headRefOid"* ]]; then
  printf '%s\n' "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
  exit 0
fi

if [[ "$1 $2" == "pr view" && "$3" =~ ^https://github.com/boxp/example/pull/[0-9]+$ ]]; then
  if [[ -n "${GH_FAKE_LOCK_MTIME_LOG:-}" && -n "${GH_FAKE_LOCK_FILE:-}" ]]; then
    before="$(stat -c %Y "${GH_FAKE_LOCK_FILE}")"
    sleep "${GH_FAKE_PR_VIEW_SLEEP_SECONDS:-0}"
    after="$(stat -c %Y "${GH_FAKE_LOCK_FILE}")"
    printf '%s %s\n' "${before}" "${after}" >>"${GH_FAKE_LOCK_MTIME_LOG}"
  elif [[ -n "${GH_FAKE_PR_VIEW_SLEEP_SECONDS:-}" ]]; then
    sleep "${GH_FAKE_PR_VIEW_SLEEP_SECONDS}"
  fi
  pr_number="${3##*/}"
  checks_var="GH_FAKE_CHECKS_${pr_number}"
  if [[ -n "${GH_FAKE_CHECKS:-}" ]]; then
    checks="${GH_FAKE_CHECKS}"
  elif [[ -n "${!checks_var:-}" ]]; then
    checks="${!checks_var}"
  else
    checks='[{"name":"runner test","status":"COMPLETED","conclusion":"SUCCESS"}]'
  fi
  draft_var="GH_FAKE_IS_DRAFT_${pr_number}"
  merge_var="GH_FAKE_MERGE_STATE_${pr_number}"
  state_var="GH_FAKE_PR_STATE_${pr_number}"
  draft="${GH_FAKE_IS_DRAFT:-false}"
  merge_state="${GH_FAKE_MERGE_STATE:-CLEAN}"
  pr_state="${GH_FAKE_PR_STATE:-OPEN}"
  if [[ -n "${!draft_var:-}" ]]; then
    draft="${!draft_var}"
  fi
  if [[ -n "${!merge_var:-}" ]]; then
    merge_state="${!merge_var}"
  fi
  if [[ -n "${!state_var:-}" ]]; then
    pr_state="${!state_var}"
  fi
  # Real GitHub returns mergeStateStatus=UNKNOWN (and a mergedAt) for merged PRs.
  merged_at="null"
  if [[ "${pr_state}" == "MERGED" ]]; then
    merged_at='"2026-10-22T10:50:58Z"'
    merge_state="UNKNOWN"
  fi
  cat <<JSON
{
  "url": "${3}",
  "state": "${pr_state}",
  "mergedAt": ${merged_at},
  "isDraft": ${draft},
  "mergeStateStatus": "${merge_state}",
  "statusCheckRollup": ${checks},
  "headRefOid": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "baseRefOid": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
}
JSON
  exit 0
fi

if [[ "$1 $2" == "pr diff" && "$3" =~ ^https://github.com/boxp/example/pull/[0-9]+$ ]]; then
  pr_number="${3##*/}"
  diff_var="GH_FAKE_DIFF_${pr_number}"
  diff="${GH_FAKE_DIFF:-diff --git a/file b/file}"
  if [[ -n "${!diff_var:-}" ]]; then
    diff="${!diff_var}"
  fi
  printf '%s\n' "${diff}"
  exit 0
fi

if [[ "$1" == "api" && "$2" =~ ^repos/boxp/(example|arch)$ && "$*" == *".default_branch"* ]]; then
  printf '%s\n' "${GH_FAKE_DEFAULT_BRANCH:-main}"
  exit 0
fi

# BOXP-935: the review diff pinned to the base...head SHAs of the PR view above.
if [[ "$1" == "api" && "$2" =~ ^repos/boxp/(example|arch)/compare/[0-9a-f]{40}\.\.\.[0-9a-f]{40}$ && "$*" == *"application/vnd.github.v3.diff"* ]]; then
  printf "%s\n" "${GH_FAKE_DIFF:-diff --git a/file b/file}"
  exit 0
fi

# compare BASE...BRANCH: "ahead" when BASE is on the default branch (listed in
# GH_FAKE_DEFAULT_SHAS, or GH_FAKE_KNOWN_SHAS when unset), "diverged" when
# GitHub only knows it from another ref, 404 otherwise.
if [[ "$1" == "api" && "$2" =~ ^repos/boxp/(example|arch)/compare/([0-9a-f]{40})\.\.\.(.+)$ ]]; then
  sha="${BASH_REMATCH[2]}"
  on_default="${GH_FAKE_DEFAULT_SHAS:-${GH_FAKE_KNOWN_SHAS:-}}"
  if [[ -n "${on_default}" ]] && grep -qx "${sha}" "${on_default}"; then
    echo ahead
    exit 0
  fi
  if [[ -n "${GH_FAKE_KNOWN_SHAS:-}" ]] && grep -qx "${sha}" "${GH_FAKE_KNOWN_SHAS}"; then
    echo diverged
    exit 0
  fi
  echo "gh: Not Found (HTTP 404)" >&2
  exit 1
fi

if [[ "$1" == "api" && "$2" =~ ^repos/boxp/(example|arch)/commits/([0-9a-f]{40})$ ]]; then
  sha="${BASH_REMATCH[2]}"
  if [[ -n "${GH_FAKE_API_LOG:-}" ]]; then
    printf '%s\n' "${sha}" >>"${GH_FAKE_API_LOG}"
  fi
  # Records whether another process holds the ticket guard during the lookup.
  # Simulates a run claiming the ticket right after the first lookup.
  if [[ -n "${GH_FAKE_LOCK_ON_LOOKUP:-}" && "${sha}" == "${GH_FAKE_LOCK_ON_SHA:-}" && ! -e "${GH_FAKE_LOCK_ON_LOOKUP}" ]]; then
    printf "%s\n" "${GH_FAKE_LOCK_CONTENT}" >"${GH_FAKE_LOCK_ON_LOOKUP}"
  elif [[ -n "${GH_FAKE_GUARD_PROBE_FILE:-}" && -e "${GH_FAKE_GUARD_PROBE_FILE}" ]]; then
    bb -e '(with-open [f (java.io.RandomAccessFile. (first *command-line-args*) "rw") c (.getChannel f)] (println (if (.tryLock c) "free" "held")))' "${GH_FAKE_GUARD_PROBE_FILE}" >>"${GH_FAKE_GUARD_PROBE_LOG}"
  fi
  if [[ -n "${GH_FAKE_KNOWN_SHAS:-}" ]] && grep -qx "${sha}" "${GH_FAKE_KNOWN_SHAS}"; then
    printf '%s\n' "${sha}"
    exit 0
  fi
  echo "gh: Not Found (HTTP 404)" >&2
  exit 1
fi

# BOXP-1135: a repository that does not exist on GitHub (fixture origin).
if [[ "$1" == "api" && "$2" =~ ^repos/boxp/missing-[a-z-]+(/.*)?$ ]]; then
  echo "gh: Not Found (HTTP 404)" >&2
  exit 1
fi

echo "unexpected gh invocation: $*" >&2
exit 1
EOF
  chmod +x "${bin_dir}/gh"
}

write_board() {
  local vault="$1"
  local body="$2"
  mkdir -p "${vault}/Boards" "${vault}/Tickets"
  cat >"${vault}/Boards/Task Board.md" <<EOF
# Task Board

## Backlog

## Ready

## In Progress
${body}

## Blocked

## Review

## Done
EOF
}

write_ticket() {
  local vault="$1"
  local ticket="$2"
  local status="$3"
  local assignee="$4"
  local repo="${5:-}"
  cat >"${vault}/Tickets/${ticket}.md" <<EOF
---
id: ${ticket}
type: task
status: ${status}
priority: medium
assignee: ${assignee}
repo: ${repo}
closed:
---

# ${ticket}: test ticket

## Summary

Test ticket.

## Acceptance Criteria

- [ ] Done

## Context

Test context.

## Plan

- [ ] Run

## Notes
EOF
}

run_tick() {
  local vault="$1"
  local state_root="$2"
  shift 2
  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state_root}" \
    CODEX_TASK_BOARD_LOCK_STALE_SECONDS="${CODEX_TASK_BOARD_LOCK_STALE_SECONDS:-180}" \
    "$@" bb "${RUNNER}" tick
}

test_review_lane_retirement_contract() {
  local tmp vault state bin prompt_log pr_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/prompt"
  pr_message=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: continue'
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"

  # Gate pass and unmerged: back to Ready with the same assignee, nobody is waited for.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-501|BOXP-501: continue]] #ticket status::in-progress"
  sed -i '/^## Review$/d' "${vault}/Boards/Task Board.md"
  write_ticket "${vault}" BOXP-501 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${prompt_log}" CODEX_FAKE_MESSAGE="${pr_message}" run_tick "${vault}" "${state}" env >"${tmp}/tick1"
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-501: continue\]\].*status::ready.*assignee::codex'
  assert_file_contains "${vault}/Tickets/BOXP-501.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-501.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-501.md" 'Ready継続: 担当 codex のまま次 run へ（自動継続 1/8）'
  assert_file_contains "${prompt_log}" 'the board has no Review lane'
  assert_file_contains "${prompt_log}" 'TASK_BOARD_RESULT: done, TASK_BOARD_RESULT: continue, or TASK_BOARD_RESULT: blocked'
  assert_file_not_contains "${prompt_log}" 'TASK_BOARD_RESULT: review'
  assert_file_not_contains "${vault}/Boards/Task Board.md" '^## Review'

  # The next tick continues it and names the head the gates passed.
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${prompt_log}" CODEX_FAKE_MESSAGE=$'merged and verified\nTASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick2"
  assert_file_contains "${prompt_log}" 'https://github.com/boxp/example/pull/123 @ aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
  assert_file_contains "${vault}/Tickets/BOXP-501.md" '^status: done$'
  assert_file_not_contains "${state}/continuation-budget.edn" 'BOXP-501'

  # A legacy marker from a run started before the rollout does not re-create Review.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-502|BOXP-502: legacy]] #ticket status::in-progress"
  sed -i '/^## Review$/d' "${vault}/Boards/Task Board.md"
  write_ticket "${vault}" BOXP-502 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >"${tmp}/tick3"
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-502: legacy\]\].*status::ready.*assignee::codex'
  assert_file_not_contains "${vault}/Boards/Task Board.md" '^## Review'
  assert_file_not_contains "${vault}/Boards/Task Board.md" 'status::review'

  # Fixable gate failure: stays with the worker in In Progress, not with a person.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-503|BOXP-503: fixable]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-503 in-progress codex
  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE="${pr_message}" run_tick "${vault}" "${state}" env >"${tmp}/tick4"
  assert_file_contains "${vault}/Tickets/BOXP-503.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-503.md" '^assignee: codex$'

  # The worker's own blocked: named input, resolver and next action, nothing merged.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-504|BOXP-504: scope]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-504 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >"${tmp}/tick5"
  assert_file_contains "${vault}/Tickets/BOXP-504.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-504.md" 'needed-input=.*resolver=.*next-action='

  # A run that never finishes stops at the finite limit and is resumed only explicitly.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-505|BOXP-505: loop]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-505 in-progress codex
  local round
  for round in 1 2 3; do
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_LIMIT=2 CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/loop${round}"
  done
  assert_file_contains "${vault}/Tickets/BOXP-505.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-505.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-505.md" 'category=continuation-limit'
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-505'
  # Stays stopped: no candidate action while it belongs to boxp.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/loop4"
  [[ ! -e "${tmp}/starts" ]] || fail 'a stopped continuation must not start again by itself'
  bb "${HELPER}" update BOXP-505 --vault "${vault}" --lane Blocked --assignee codex >/dev/null
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_LIMIT=2 CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/loop5"
  assert_file_contains "${vault}/Tickets/BOXP-505.md" '^status: ready$'

  # A leftover Review card: with a worker it is continued, for boxp it stays visible.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-506|BOXP-506: worker]] #ticket status::in-progress"
  sed -i '/BOXP-506/d; s/^## Review$/## Review\n\n- [ ] [[Tickets\/BOXP-506|BOXP-506: worker]] #ticket status::review\n- [ ] [[Tickets\/BOXP-507|BOXP-507: owner]] #ticket status::review/' "${vault}/Boards/Task Board.md"
  write_ticket "${vault}" BOXP-506 review codex
  write_ticket "${vault}" BOXP-507 review boxp
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/legacy"
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-506: worker\]\].*status::ready'
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-507: owner\]\].*status::review'
  bb "${HELPER}" update BOXP-507 --vault "${vault}" --lane Blocked >/dev/null
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-507:.*status::blocked'
}

test_parallel_codex_runs() {
  local tmp vault state bin log first_start second_start start_delta
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  log="${tmp}/starts.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-101|BOXP-101: first]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-102|BOXP-102: second]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-101 in-progress codex
  write_ticket "${vault}" BOXP-102 in-progress codex

  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${log}" CODEX_FAKE_SLEEP=2 run_tick "${vault}" "${state}" env >/tmp/task-board-parallel.out

  [[ "$(wc -l <"${log}")" -eq 2 ]] || fail "expected two fake codex starts"
  first_start="$(awk 'NR == 1 {print $2}' "${log}")"
  second_start="$(awk 'NR == 2 {print $2}' "${log}")"
  start_delta=$((second_start - first_start))
  [[ "${start_delta#-}" -le 1 ]] || fail "expected fake codex starts within 1s, got ${start_delta}s"
  assert_file_contains "${vault}/Boards/Task Board.md" 'status::done'
  assert_file_contains "${vault}/Tickets/BOXP-101.md" '^status: done$'
  assert_file_contains "${vault}/Tickets/BOXP-102.md" '^status: done$'
}

test_fable_stream_json() {
  local tmp vault state bin last_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-149|BOXP-149: stream]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-149 in-progress fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_STREAM_JSON=true CLAUDE_FAKE_STREAM_DELAY=3 run_tick "${vault}" "${state}" env >/tmp/task-board-stream.out
  assert_file_contains "${vault}/Tickets/BOXP-149.md" '^status: done$'
  last_message="$(find "${state}/runs/BOXP-149" -name last-message.md -print | head -n 1)"
  [[ "$(cat "${last_message}")" == 'TASK_BOARD_RESULT: done' ]] || fail "unexpected stream result"
  [[ -f "${state}/ai-ops/subscription/claude.json" ]] || fail "missing subscription snapshot"
  local observed finished
  observed="$(bb -e '(require (quote cheshire.core)) (println (:observed_at (cheshire.core/parse-string (slurp (first *command-line-args*)) true)))' "${state}/ai-ops/subscription/claude.json")"
  finished="$(stat -c %Y "$(find "${state}/runs/BOXP-149" -name events.jsonl -print -quit)")"
  ((observed <= finished - 2)) || fail "subscription observation was delayed until process exit"
}

agent_source_file() {
  # Mutation coverage inlines the parts into the entry in its sandbox.
  if grep -q '^(defn run-agent!' "${RUNNER}"; then
    echo "${RUNNER}"
  else
    echo "${RUNNER%/*}/runner/04-agents.bb"
  fi
}

test_claude_pump_drains_when_events_log_cannot_open() {
  local tmp
  tmp="$(mktemp -d)"
  mkdir -p "${tmp}/events.jsonl"
  TEST_RUNNER="${RUNNER}" TEST_AGENT_SOURCE="$(agent_source_file)" TEST_STATE="${tmp}/state" TEST_LOG_PATH="${tmp}/events.jsonl" bb -e '
    (require (quote [clojure.java.io :as io]) (quote [clojure.string :as str]) (quote [cheshire.core :as json]))
    (load-file (str (.getParent (io/file (System/getenv "TEST_RUNNER"))) "/ai_subscription_usage.bb"))
    (def subscription-module-loaded? (atom true))
    (defn root [] (System/getenv "TEST_STATE"))
    (def warnings (atom []))
    (defn log! [message] (swap! warnings conj message))
    (defn sanitize-claude-line [line] line)
    (with-open [reader (java.io.PushbackReader. (io/reader (System/getenv "TEST_AGENT_SOURCE")))]
      (loop []
        (let [form (read {:eof nil} reader)]
          (when form
            (when (and (seq? form) (= (first form) (quote defn)) (contains? (quote #{pump-claude-stream! await-claude-pump!}) (second form)))
              (eval form))
            (when-not (resolve (quote await-claude-pump!)) (recur))))))
    (let [input (java.io.ByteArrayInputStream. (.getBytes (str (apply str (repeat 10000 "{\"type\":\"assistant\"}\n")) "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed\"}}\n" "{\"type\":\"result\",\"result\":\"TASK_BOARD_RESULT: done\"}\n") "UTF-8"))]
      (assert (= "TASK_BOARD_RESULT: done" (:result (pump-claude-stream! input (System/getenv "TEST_LOG_PATH")))))
      (assert (zero? (.available input)))
      (assert (= "allowed" (get-in (ai-subscription-usage/snapshot (str (root) "/ai-ops/subscription/claude.json")) [:data :rate_limit_info :status])))
      (assert (= 1 (count (filter #(str/includes? % "claude events log open failed") @warnings)))))
    ;; The pump attributes events to the scope fixed at process start, not to the
    ;; login at receive time.
    (let [home (str (System/getenv "TEST_STATE") "-home")
          state (str (System/getenv "TEST_STATE") "-switch")
          snapshot-path (str state "/ai-ops/subscription/claude.json")
          event-line "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed\"}}\n"
          pump! (fn [scope] (with-redefs [root (constantly state)]
                              (pump-claude-stream! (java.io.ByteArrayInputStream. (.getBytes event-line "UTF-8")) (System/getenv "TEST_LOG_PATH") (atom {}) scope)))
          old-home (System/getProperty "user.home")]
      (babashka.fs/create-dirs home)
      (spit (str home "/.claude.json") (json/generate-string {:oauthAccount {:accountUuid "account-b"}}))
      (System/setProperty "user.home" home)
      (try
        (pump! "scope-of-account-a")
        (assert (not (babashka.fs/exists? snapshot-path)) "event of a run started under another account must not be recorded")
        (pump! (ai-subscription-usage/claude-account-scope))
        (assert (babashka.fs/exists? snapshot-path) "event of a run under the current account must be recorded")
        (finally (System/setProperty "user.home" old-home))))
    ;; The caller may stop waiting for the drain (deref timeout): the shared
    ;; summary atom must already hold the result while the stream is still open.
    (let [out (java.io.PipedOutputStream.)
          in (java.io.PipedInputStream. out)
          summary (atom {})
          pump (future (pump-claude-stream! in (System/getenv "TEST_LOG_PATH") summary))]
      (.write out (.getBytes "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"late\"}]}}\n{\"type\":\"result\",\"result\":\"TASK_BOARD_RESULT: blocked\"}\n" "UTF-8"))
      (.flush out)
      (loop [n 0]
        (when (and (not= "TASK_BOARD_RESULT: blocked" (:result @summary)) (< n 200))
          (Thread/sleep 25)
          (recur (inc n))))
      (assert (= "TASK_BOARD_RESULT: blocked" (:result @summary)))
      (assert (= "late" (get-in @summary [:assistant :message :content 0 :text])))
      (assert (not (realized? pump)))
      (.close out)
      (assert (= "TASK_BOARD_RESULT: blocked" (:result (deref pump 5000 nil)))))
    ;; await-claude-pump!: when the drain outlives the grace period, keep
    ;; polling until the late result line arrives instead of reading the atom once.
    (let [out (java.io.PipedOutputStream.)
          in (java.io.PipedInputStream. out)
          summary (atom {})
          pump (future (pump-claude-stream! in (System/getenv "TEST_LOG_PATH") summary))
          _ (.write out (.getBytes "{\"type\":\"assistant\"}\n" "UTF-8"))
          _ (.flush out)
          writer (future (Thread/sleep 700)
                         (.write out (.getBytes "{\"type\":\"result\",\"result\":\"TASK_BOARD_RESULT: review\"}\n" "UTF-8"))
                         (.flush out))
          started (System/currentTimeMillis)
          awaited (await-claude-pump! pump summary 100 10000)]
      (assert (= "TASK_BOARD_RESULT: review" (:result awaited)))
      (assert (< (- (System/currentTimeMillis) started) 9000))
      (assert (not (realized? pump)))
      (deref writer 5000 nil)
      (.close out)
      (deref pump 5000 nil)
      (assert (some #(str/includes? % "final result received") @warnings)))
    ;; ...and gives up at max-ms when no result ever arrives, returning what it has.
    (let [out (java.io.PipedOutputStream.)
          in (java.io.PipedInputStream. out)
          summary (atom {})
          pump (future (pump-claude-stream! in (System/getenv "TEST_LOG_PATH") summary))
          _ (.write out (.getBytes "{\"type\":\"assistant\"}\n" "UTF-8"))
          _ (.flush out)
          started (System/currentTimeMillis)
          awaited (await-claude-pump! pump summary 100 1200)]
      (assert (nil? (:result awaited)))
      (assert (:json? awaited))
      (assert (>= (- (System/currentTimeMillis) started) 1000))
      (.close out)
      (deref pump 5000 nil)
      (assert (some #(str/includes? % "no final result received") @warnings)))'
}

prepare_log_failure_runner() {
  local tmp="$1"
  cp "$(dirname "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_runner.bb")"/*.bb "${tmp}/runner/"
  cp -R "${ROOT_DIR}/docker/codex-workspace/task-board/runner" "${tmp}/runner/"
  RUNNER="${tmp}/runner/task_board_runner.bb"
  local source
  source="$(agent_source_file)"
  # Make the runner create a directory at the run's events.jsonl path so every
  # log open/write fails while the agent is still streaming its result.
  sed -i '/^(defn run-agent!/,/^    (fs\/create-dirs dir)$/ s|^    (fs/create-dirs dir)$|    (fs/create-dirs dir)\n    (fs/create-dirs stdout-path)|' "${source}"
  grep -q '(fs/create-dirs stdout-path)' "${source}" || fail "runner patch for log failure did not apply"
}

test_claude_result_survives_events_log_failure() {
  local tmp vault state bin last_message RUNNER
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${tmp}/runner"
  prepare_log_failure_runner "${tmp}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-144|BOXP-144: log failure]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-144 in-progress claude-sonnet
  PATH="${bin}:$PATH" CLAUDE_FAKE_STREAM_JSON=true run_tick "${vault}" "${state}" env >/tmp/task-board-log-failure.out
  last_message="$(find "${state}/runs/BOXP-144" -name last-message.md -print -quit)"
  [[ "$(cat "${last_message}")" == 'TASK_BOARD_RESULT: done' ]] || fail "result lost when events log cannot be written"
  assert_file_contains "${vault}/Tickets/BOXP-144.md" '^status: done$'
  [[ -d "$(dirname "${last_message}")/events.jsonl" ]] || fail "events log path was not blocked"
}

test_claude_stream_progress_prevents_idle_timeout_when_log_unwritable() {
  local tmp vault state bin last_message RUNNER
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${tmp}/runner"
  prepare_log_failure_runner "${tmp}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-145|BOXP-145: streaming progress]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-145 in-progress claude-sonnet
  PATH="${bin}:$PATH" CLAUDE_FAKE_STREAM_JSON=true CLAUDE_FAKE_STREAM_PROGRESS_COUNT=6 CLAUDE_FAKE_STREAM_PROGRESS_INTERVAL=0.5 CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 run_tick "${vault}" "${state}" env >/tmp/task-board-stream-progress-log-failure.out
  last_message="$(find "${state}/runs/BOXP-145" -name last-message.md -print -quit)"
  [[ "$(cat "${last_message}")" == 'TASK_BOARD_RESULT: done' ]] || fail "result lost when streaming with an unwritable log"
  assert_file_contains "${vault}/Tickets/BOXP-145.md" '^status: done$'
  assert_run_summary_contains "${state}" BOXP-145 ':idle-timeout\? false'
  [[ -d "$(dirname "${last_message}")/events.jsonl" ]] || fail "events log path was not blocked"
}

test_claude_events_log_omits_tool_payloads() {
  local tmp vault state bin events last_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-148|BOXP-148: stream privacy]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-148 in-progress fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_STREAM_JSON=true run_tick "${vault}" "${state}" env >/tmp/task-board-stream-privacy.out
  events="$(find "${state}/runs/BOXP-148" -name events.jsonl -print -quit)"
  last_message="$(find "${state}/runs/BOXP-148" -name last-message.md -print -quit)"
  assert_file_not_contains "${events}" 'SECRET_TOOL_INPUT|SECRET_TOOL_OUTPUT|SECRET_RATE_LIMIT|SECRET_WINDOW|SECRET_WS_INPUT|SECRET_TEXT_EXTRA|"secret"|secret-uuid|session_id|"uuid"'
  assert_file_contains "${events}" '"status":"allowed"'
  assert_file_contains "${events}" '"utilization":0.2'
  assert_file_contains "${events}" '"name":"Bash"'
  assert_file_contains "${events}" 'working'
  assert_file_contains "${events}" 'TASK_BOARD_RESULT: done'
  [[ "$(cat "${last_message}")" == 'TASK_BOARD_RESULT: done' ]] || fail "unexpected stream result"
  [[ -f "${state}/ai-ops/subscription/claude.json" ]] || fail "missing subscription snapshot"
}

test_claude_run_survives_subscription_snapshot_failure() {
  local tmp vault state bin events last_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/ai-ops"
  # A regular file where the snapshot directory should be makes every
  # record-claude-rate-limit! call throw; the run itself must still finish.
  : >"${state}/ai-ops/subscription"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-145|BOXP-145: snapshot failure]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-145 in-progress fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_STREAM_JSON=true run_tick "${vault}" "${state}" env >/tmp/task-board-snapshot-failure.out
  events="$(find "${state}/runs/BOXP-145" -name events.jsonl -print -quit)"
  last_message="$(find "${state}/runs/BOXP-145" -name last-message.md -print -quit)"
  assert_file_contains "${events}" 'TASK_BOARD_RESULT: done'
  [[ "$(cat "${last_message}")" == 'TASK_BOARD_RESULT: done' ]] || fail "run must finish when the subscription snapshot cannot be written"
  assert_file_contains "${vault}/Tickets/BOXP-145.md" '^status: done$'
  [[ -f "${state}/ai-ops/subscription" ]] || fail "placeholder must stay a file"
}

test_subscription_metrics_disabled_removes_prom() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-146|BOXP-146: metrics]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-146 in-progress codex
  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >/tmp/task-board-metrics-on.out
  [[ -f "${state}/ai-ops/subscription-usage.prom" ]] || fail "missing subscription metrics"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-147|BOXP-147: metrics disabled]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-147 in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_SUBSCRIPTION_METRICS=false run_tick "${vault}" "${state}" env >/tmp/task-board-metrics-off.out
  [[ ! -e "${state}/ai-ops/subscription-usage.prom" ]] || fail "subscription metrics still present"
}

test_fable_assignee_runs_via_claude() {
  local tmp vault state bin prompt_log args_log summary last_message events
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/claude-prompt.log"
  args_log="${tmp}/claude-args.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-150|BOXP-150: fable]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-150 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
    CLAUDE_FAKE_ARG_LOG="${args_log}" \
    CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable.out

  assert_file_contains "${args_log}" '.*--print --output-format stream-json --verbose.*--agent fable'
  assert_file_not_contains "${args_log}" '--model'
  assert_file_not_contains "${args_log}" 'BOXP-150'
  assert_file_contains "${prompt_log}" '^Task Board assignee/agent: fable$'
  assert_file_contains "${prompt_log}" 'Fable routing policy'
  assert_file_contains "${prompt_log}" 'gpt-6.3-astra'
  assert_file_contains "${prompt_log}" 'codex-astra'
  assert_file_contains "${prompt_log}" 'Delegate long investigation, implementation, file editing, and test execution to Codex'
  assert_file_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
  assert_file_contains "${prompt_log}" 'Do not fall back to another API key'
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-150\|BOXP-150: fable\]\].*status::done'
  assert_file_contains "${vault}/Tickets/BOXP-150.md" '^status: done$'
  summary="$(find "${state}/runs/BOXP-150" -name summary.edn -print | sort | tail -n 1)"
  last_message="$(find "${state}/runs/BOXP-150" -name last-message.md -print | sort | tail -n 1)"
  events="$(find "${state}/runs/BOXP-150" -name events.jsonl -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':agent "fable"'
  assert_file_contains "${last_message}" '^TASK_BOARD_RESULT: done$'
  assert_file_contains "${events}" '^TASK_BOARD_RESULT: done$'
}

test_explicit_claude_assignees_use_fixed_models_and_pinned_binary() {
  local tmp vault state path_bin pinned_bin args_log args_dir prompt_log executable_log assignee model ticket
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  path_bin="${tmp}/path-bin"
  pinned_bin="${tmp}/pinned-bin"
  args_log="${tmp}/claude-args.log"
  args_dir="${tmp}/claude-args"
  prompt_log="${tmp}/claude-prompt.log"
  executable_log="${tmp}/claude-executable.log"
  mkdir -p "${path_bin}" "${pinned_bin}"
  make_fake_claude "${path_bin}"
  make_fake_claude "${pinned_bin}"

  for assignee in claude-fable claude-opus claude-sonnet; do
    case "${assignee}" in
      claude-fable)
        model=claude-fable-5-2
        ticket=BOXP-163
        ;;
      claude-opus)
        model=claude-opus-5-5
        ticket=BOXP-164
        ;;
      claude-sonnet)
        model=claude-sonnet-5-5
        ticket=BOXP-165
        ;;
    esac
    write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: ${assignee}]] #ticket status::in-progress"
    write_ticket "${vault}" "${ticket}" in-progress "${assignee}"
    : >"${prompt_log}"

    PATH="${path_bin}:$PATH" \
      CODEX_TASK_BOARD_CLAUDE_BIN="${pinned_bin}/claude" \
      CLAUDE_FAKE_ARG_LOG="${args_log}" \
      CLAUDE_FAKE_ARG_LOG_DIR="${args_dir}" \
      CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
      CLAUDE_FAKE_EXECUTABLE_LOG="${executable_log}" \
      CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
      run_tick "${vault}" "${state}" env >/tmp/task-board-"${assignee}".out

    assert_file_contains "${args_dir}/${ticket}.log" "--model ${model}"
    assert_file_not_contains "${args_dir}/${ticket}.log" '--agent'
    assert_file_contains "${prompt_log}" "^Task Board assignee/agent: ${assignee}$"
    assert_file_contains "${prompt_log}" 'Claude Code routing policy'
    case "${assignee}" in
      claude-fable | claude-opus)
        assert_file_contains "${prompt_log}" 'Delegate independent investigation, implementation, file editing, and test execution to Codex'
        assert_file_contains "${prompt_log}" 'gpt-6.1-terra'
        assert_file_contains "${prompt_log}" 'Retain final judgment and verify delegated results'
        assert_file_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
        assert_file_contains "${prompt_log}" 'Do not fall back to another API key'
        ;;
      claude-sonnet)
        assert_file_not_contains "${prompt_log}" 'Delegate independent investigation, implementation, file editing, and test execution to Codex'
        ;;
    esac
    assert_file_not_contains "${prompt_log}" 'Fable routing policy'
    # The prompt must contain the literal ~ path.
    # shellcheck disable=SC2088
    assert_file_contains "${prompt_log}" "~/.claude/skills/obsidian-task-board/bin/task-board.bb append-note ${ticket}"
    assert_run_summary_contains "${state}" "${ticket}" ":agent \"${assignee}\""
    assert_run_summary_contains "${state}" "${ticket}" ':status :succeeded'
    assert_run_summary_contains "${state}" "${ticket}" ':exit-code 0'
    assert_file_contains "${vault}/Tickets/${ticket}.md" '^status: done$'
  done

  [[ "$(sort -u "${executable_log}")" == "${pinned_bin}/claude" ]] ||
    fail 'expected explicit Claude binary to win over PATH shadow'
}

test_fable_model_environment_is_legacy_only() {
  local tmp vault state bin args_log args_dir
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  args_log="${tmp}/claude-args.log"
  args_dir="${tmp}/claude-args"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"

  write_board "${vault}" "- [ ] [[Tickets/BOXP-159|BOXP-159: legacy fable]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-160|BOXP-160: fixed opus]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-159 in-progress fable
  write_ticket "${vault}" BOXP-160 in-progress claude-opus

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_FABLE_MODEL=legacy-fable-model \
    CODEX_TASK_BOARD_FABLE_AGENT=legacy-fable-agent \
    CODEX_TASK_BOARD_FABLE_EXTRA_ARGS='--model legacy-extra-model' \
    CLAUDE_FAKE_ARG_LOG="${args_log}" \
    CLAUDE_FAKE_ARG_LOG_DIR="${args_dir}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable-model-scope.out

  assert_file_contains "${args_dir}/BOXP-159.log" '--model legacy-fable-model'
  assert_file_contains "${args_dir}/BOXP-159.log" '--agent legacy-fable-agent'
  assert_file_contains "${args_dir}/BOXP-159.log" '--model legacy-extra-model'
  assert_file_contains "${args_dir}/BOXP-160.log" '--model claude-opus-5-5'
  assert_file_not_contains "${args_dir}/BOXP-160.log" '--agent'
  assert_file_not_contains "${args_dir}/BOXP-160.log" 'legacy-fable-model'
  assert_file_not_contains "${args_dir}/BOXP-160.log" 'legacy-extra-model'
}

test_explicit_claude_error_and_review_markers_are_processed() {
  local tmp vault state bin summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"

  write_board "${vault}" "- [ ] [[Tickets/BOXP-161|BOXP-161: claude error]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-161 in-progress claude-sonnet
  PATH="${bin}:$PATH" CLAUDE_FAKE_EXIT=1 run_tick "${vault}" "${state}" env >/tmp/task-board-claude-error.out
  assert_file_contains "${vault}/Tickets/BOXP-161.md" '^status: blocked$'
  assert_run_summary_contains "${state}" BOXP-161 ':agent "claude-sonnet"'
  assert_run_summary_contains "${state}" BOXP-161 ':status :blocked'
  assert_run_summary_contains "${state}" BOXP-161 ':exit-code 1'

  write_board "${vault}" "- [ ] [[Tickets/BOXP-162|BOXP-162: claude review]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-162 in-progress claude-opus
  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-claude-review.out
  assert_file_contains "${vault}/Tickets/BOXP-162.md" '^status: ready$'
  assert_run_summary_contains "${state}" BOXP-162 ':agent "claude-opus"'
  summary="$(find "${state}/runs/BOXP-162" -name last-message.md -print | sort | tail -n 1)"
  assert_file_contains "${summary}" '^TASK_BOARD_RESULT: review$'

  write_board "${vault}" "- [ ] [[Tickets/BOXP-166|BOXP-166: missing marker]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-166 in-progress claude-fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_MESSAGE='completed without a task board marker' run_tick "${vault}" "${state}" env >/tmp/task-board-claude-missing-marker.out
  assert_file_contains "${vault}/Tickets/BOXP-166.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-166.md" '^assignee: claude-fable$'
  assert_run_summary_contains "${state}" BOXP-166 ':status :retrying'

  write_board "${vault}" "- [ ] [[Tickets/BOXP-167|BOXP-167: blocked marker]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-167 in-progress claude-fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >/tmp/task-board-claude-blocked-marker.out
  assert_file_contains "${vault}/Tickets/BOXP-167.md" '^status: blocked$'
}

test_fable_agent_idle_timeout_retries() {
  local tmp vault state bin summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-154|BOXP-154: stalled fable]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-154 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_SLEEP=2 \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable-timeout.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-154\|BOXP-154: stalled fable\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-154.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-154.md" 'No agent progress was logged before the idle timeout; the run was stopped and will be retried automatically'
  summary="$(find "${state}/runs/BOXP-154" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':idle-timeout\? true'

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_SLEEP=2 \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable-timeout-retry.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-154\|BOXP-154: stalled fable\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-154.md" '^status: in-progress$'
}

test_fable_idle_timeout_stops_agent_children() {
  local tmp vault state bin child_pid_file child_pid child_state
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  child_pid_file="${tmp}/child.pid"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-156|BOXP-156: child process]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-156 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_CHILD_PID_FILE="${child_pid_file}" \
    CLAUDE_FAKE_CHILD_SLEEP=30 \
    CLAUDE_FAKE_CHILD_IGNORES_TERM=true \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable-child-timeout.out

  child_pid="$(cat "${child_pid_file}")"
  if kill -0 "${child_pid}" 2>/dev/null; then
    # The process group is stopped correctly, but its orphaned child can remain
    # as a zombie until PID 1 reaps it. A zombie has no running agent process.
    child_state="$(ps -o stat= -p "${child_pid}" 2>/dev/null | tr -d '[:space:]' || true)"
    [[ "${child_state}" == Z* ]] || ! kill -0 "${child_pid}" 2>/dev/null ||
      fail "expected idle timeout to stop Fable child process ${child_pid} (state=${child_state:-unknown})"
  fi
}

test_invalid_idle_timeout_does_not_start_agent() {
  local tmp vault state bin start_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  start_log="${tmp}/starts.log"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-158|BOXP-158: invalid timeout]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-158 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_START_LOG="${start_log}" \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=-1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-invalid-idle-timeout.out

  [[ ! -e "${start_log}" ]] || fail "expected invalid idle timeout to prevent Fable startup"
  assert_file_contains "${vault}/Tickets/BOXP-158.md" '^status: blocked$'
}

test_fable_progress_prevents_idle_timeout() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-155|BOXP-155: long fable]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-155 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_PROGRESS_FILE="${vault}/Tickets/BOXP-155.md" \
    CLAUDE_FAKE_PROGRESS_COUNT=4 \
    CLAUDE_FAKE_PROGRESS_INTERVAL=0.4 \
    CLAUDE_FAKE_SLEEP=1 \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-fable-progress.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-155\|BOXP-155: long fable\]\].*status::done'
  assert_file_contains "${vault}/Tickets/BOXP-155.md" '^status: done$'
}

test_codex_sol_assignee_includes_delegation_policy() {
  local tmp vault state bin prompt_log summary last_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-152|BOXP-152: codex-sol]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-152 in-progress codex-sol

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-codex-sol.out

  assert_file_contains "${prompt_log}" '^Task Board assignee/agent: codex-sol$'
  assert_file_contains "${prompt_log}" 'High-cost model routing policy'
  assert_file_contains "${prompt_log}" 'You are the codex-sol high-cost entry point'
  assert_file_contains "${prompt_log}" 'Delegate independent investigation, implementation, and verification to lower-cost models whenever practical'
  assert_file_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
  assert_file_contains "${prompt_log}" 'Do not fall back to another API key'
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-152\|BOXP-152: codex-sol\]\].*status::done'
  assert_file_contains "${vault}/Tickets/BOXP-152.md" '^status: done$'
  summary="$(find "${state}/runs/BOXP-152" -name summary.edn -print | sort | tail -n 1)"
  last_message="$(find "${state}/runs/BOXP-152" -name last-message.md -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':agent "codex-sol"'
  assert_file_contains "${last_message}" '^TASK_BOARD_RESULT: done$'
}

test_codex_full_assignee_includes_delegation_policy() {
  local tmp vault state bin prompt_log summary last_message
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-153|BOXP-153: codex-full]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-153 in-progress codex-full

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-codex-full.out

  assert_file_contains "${prompt_log}" '^Task Board assignee/agent: codex-full$'
  assert_file_contains "${prompt_log}" 'High-cost model routing policy'
  assert_file_contains "${prompt_log}" 'You are the codex-full high-cost entry point'
  assert_file_contains "${prompt_log}" 'Delegate independent investigation, implementation, and verification to lower-cost models whenever practical'
  assert_file_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
  assert_file_contains "${prompt_log}" 'Do not fall back to another API key'
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-153\|BOXP-153: codex-full\]\].*status::done'
  assert_file_contains "${vault}/Tickets/BOXP-153.md" '^status: done$'
  summary="$(find "${state}/runs/BOXP-153" -name summary.edn -print | sort | tail -n 1)"
  last_message="$(find "${state}/runs/BOXP-153" -name last-message.md -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':agent "codex-full"'
  assert_file_contains "${last_message}" '^TASK_BOARD_RESULT: done$'
}

test_unsupported_assignee_is_ignored() {
  local tmp vault state bin codex_log claude_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  codex_log="${tmp}/codex-starts.log"
  claude_log="${tmp}/claude-starts.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-151|BOXP-151: human]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-168|BOXP-168: invalid Claude route]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-151 in-progress boxp
  write_ticket "${vault}" BOXP-168 in-progress claude-unknown

  PATH="${bin}:$PATH" \
    CODEX_FAKE_START_LOG="${codex_log}" \
    CLAUDE_FAKE_START_LOG="${claude_log}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-unsupported-assignee.out

  [[ ! -e "${codex_log}" ]] || fail "expected codex not to start for unsupported assignee"
  [[ ! -e "${claude_log}" ]] || fail "expected claude not to start for unsupported assignee"
  [[ ! -d "${state}/runs/BOXP-151" ]] || fail "expected no run directory for unsupported assignee"
  [[ ! -d "${state}/runs/BOXP-168" ]] || fail "expected no run directory for invalid Claude assignee"
  assert_file_contains "${vault}/Tickets/BOXP-151.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-168.md" '^status: in-progress$'
  assert_file_contains /tmp/task-board-unsupported-assignee.out 'no supported-agent-assigned Task Board tickets'
}

test_stale_lock_recovers() {
  local tmp vault state bin old_run
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260703T000000Z"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-201/${old_run}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-201|BOXP-201: stale]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-201 in-progress codex
  cat >"${state}/locks/BOXP-201.edn" <<EOF
{:ticket "BOXP-201" :run-id "${old_run}" :action :implement :lane "In Progress" :heartbeat-at "2000-01-01T00:00:00Z"}
EOF

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=1 run_tick "${vault}" "${state}" env >/tmp/task-board-stale.out

  assert_file_contains "${state}/runs/BOXP-201/${old_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${vault}/Tickets/BOXP-201.md" 'marked interrupted after heartbeat timeout'
  assert_file_contains "${vault}/Tickets/BOXP-201.md" '^status: done$'
  [[ ! -e "${state}/locks/BOXP-201.edn" ]] || fail "expected stale lock to be released"
}

# BOXP-621: no case reached close-corrupt-lock!. A lock file that cannot be read
# must not wedge the ticket forever, and clearing it is written to the ticket.
test_corrupt_lock_is_cleared_and_noted() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-202|BOXP-202: corrupt]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-202 in-progress codex
  printf '{:ticket "BOXP-202" :run-id\n' >"${state}/locks/BOXP-202.edn"

  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >"${tmp}/tick.out"

  assert_file_contains "${vault}/Tickets/BOXP-202.md" 'Codex lock file was corrupt and was cleared so the runner can recover.'
  assert_file_contains "${vault}/Tickets/BOXP-202.md" 'started from In Progress with action implement'
  [[ ! -e "${state}/locks/BOXP-202.edn" ]] || fail "expected the corrupt lock to be cleared"
  rm -rf "${tmp}"
}

test_planned_shutdown_lock_recovers_immediately() {
  local tmp vault state bin old_run lock_snapshot replacement_run started elapsed heartbeat
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260710T000000Z"
  lock_snapshot="${tmp}/new-lock.edn"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-202/${old_run}" "${state}/owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-202|BOXP-202: planned restart]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-202 in-progress codex
  cat >"${state}/owners/old-pod.edn" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :host "old-pod" :pid 10 :started-at "${heartbeat}"}
EOF
  cat >"${state}/locks/BOXP-202.edn" <<EOF
{:ticket "BOXP-202" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "${heartbeat}"}
EOF

  CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=old-pod \
    bb "${RUNNER}" prepare-shutdown >/tmp/task-board-prepare-shutdown.out
  assert_file_contains "${state}/terminating-owners/old-pod.edn" ':instance-id "old-instance"'

  started="${SECONDS}"
  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_TASK_BOARD_RUN_TIMESTAMP="${old_run}" \
    CODEX_FAKE_LOCK_FILE="${state}/locks/BOXP-202.edn" \
    CODEX_FAKE_LOCK_SNAPSHOT="${lock_snapshot}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-planned-recovery.out
  elapsed=$((SECONDS - started))
  replacement_run="$(sed -n 's/.*:run-id "\([^"]*\)".*/\1/p' "${lock_snapshot}" | head -n 1)"

  [[ "${elapsed}" -lt 5 ]] || fail "expected planned shutdown recovery under 5s in simulation, got ${elapsed}s"
  [[ "${replacement_run}" == "${old_run}-"* ]] || fail "expected a unique replacement run ID for the same timestamp, got ${replacement_run}"
  assert_file_contains "${state}/runs/BOXP-202/${old_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${state}/runs/BOXP-202/${old_run}/summary.edn" ':reason "planned workspace shutdown"'
  assert_file_contains "${state}/runs/BOXP-202/${replacement_run}/summary.edn" ':status :succeeded'
  assert_file_contains "${vault}/Tickets/BOXP-202.md" 'marked interrupted after planned workspace shutdown of owner old-pod'
  assert_file_contains "${vault}/Tickets/BOXP-202.md" '^status: done$'
  assert_file_contains "${lock_snapshot}" ':owner-id "new-pod"'
  assert_file_contains "${lock_snapshot}" ':owner-instance-id "new-instance"'
  [[ ! -e "${state}/terminating-owners/old-pod.edn" ]] || fail "expected recovered owner marker to be removed"
  [[ ! -e "${state}/locks/BOXP-202.edn" ]] || fail "expected replacement run to release its lock"
  echo "planned shutdown recovery simulation passed in ${elapsed}s"
}

test_cross_process_lock_guard_preserves_replacement_lock() {
  local tmp vault state old_run heartbeat signal recover_pid replacement
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  old_run="20260710T000050Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  signal="${tmp}/before-delete"
  mkdir -p "${state}/locks" "${state}/runs/BOXP-205/${old_run}"
  write_board "${vault}" ""
  cat >"${state}/locks/BOXP-205.edn" <<EOF
{:ticket "BOXP-205" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "2000-01-01T00:00:00Z"}
EOF

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_TASK_BOARD_TEST_BEFORE_LOCK_DELETE_SIGNAL="${signal}" \
    CODEX_TASK_BOARD_TEST_BEFORE_LOCK_DELETE_MILLIS=1500 \
    bb "${RUNNER}" recover >/tmp/task-board-cross-process-recover.out 2>&1 &
  recover_pid=$!

  for _attempt in $(seq 1 50); do
    [[ -e "${signal}" ]] && break
    sleep 0.1
  done
  if [[ ! -e "${signal}" ]]; then
    kill -KILL "${recover_pid}" 2>/dev/null || true
    wait "${recover_pid}" 2>/dev/null || true
    fail "expected recovery process to reach guarded compare-and-delete"
  fi

  replacement="{:ticket \"BOXP-205\" :run-id \"replacement-run\" :action :implement :lane \"In Progress\" :owner-id \"replacement-pod\" :owner-instance-id \"replacement-instance\" :heartbeat-at \"${heartbeat}\"}"
  bb -e '
    (let [[guard-path lock-path content] *command-line-args*
          guard-file (java.io.File. guard-path)]
      (.mkdirs (.getParentFile guard-file))
      (with-open [file (java.io.RandomAccessFile. guard-file "rw")
                  channel (.getChannel file)]
        (let [_file-lock (.lock channel)]
          (spit lock-path (str content "\n")))))' \
    "${state}/lock-guards/BOXP-205.lock" \
    "${state}/locks/BOXP-205.edn" \
    "${replacement}"

  wait "${recover_pid}"
  assert_file_contains "${state}/locks/BOXP-205.edn" ':run-id "replacement-run"'
  assert_file_contains "${state}/locks/BOXP-205.edn" ':owner-id "replacement-pod"'
  assert_file_contains "${state}/runs/BOXP-205/${old_run}/summary.edn" ':status :interrupted'
}

# BOXP-737: only the current lock owner runs the end-of-run lifecycle commit.
# The fake agent plays "runner B took the lock over while runner A was paused"
# (lock replaced under the same ticket guard, or removed) before it returns
# done; the expectations come from the runner spec (Projects/codex-task-board-runner
# spec, R1-R5), not from the implementation.
make_lock_takeover_codex() {
  local bin_dir="$1"
  cat >"${bin_dir}/codex" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
last=""
while [[ $# -gt 0 ]]; do
  case "$1" in --output-last-message) last="$2"; shift 2 ;; *) shift ;; esac
done
prompt="$(cat)"
ticket="$(printf '%s\n' "${prompt}" | sed -n 's/^Ticket: //p' | head -n 1)"
mode="$(printf '%s' "${FAKE_TAKEOVER:-}" | tr ',' '\n' | sed -n "s/^${ticket}=//p")"
if [[ -n "${mode}" ]]; then
  content=""
  [[ "${mode}" == replace ]] &&
    content="{:ticket \"${ticket}\" :run-id \"runner-b-run\" :action :implement :lane \"In Progress\" :owner-id \"runner-b\" :owner-instance-id \"runner-b-1\" :heartbeat-at \"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}"
  bb -e '
    (let [[guard lock content] *command-line-args*
          f (java.io.File. guard)]
      (.mkdirs (.getParentFile f))
      (with-open [raf (java.io.RandomAccessFile. f "rw") ch (.getChannel raf)]
        (let [_l (.lock ch)]
          (if (= "" content)
            (.delete (java.io.File. lock))
            (spit lock (str content "\n"))))))' \
    "${FAKE_STATE}/lock-guards/${ticket}.lock" "${FAKE_STATE}/locks/${ticket}.edn" "${content}"
fi
mkdir -p "$(dirname "${last}")"
printf '%s\n' "${CODEX_FAKE_MESSAGE:-TASK_BOARD_RESULT: done}" >"${last}"
SH
  chmod +x "${bin_dir}/codex"
}

assert_lock_lost_run_left_ticket_alone() {
  local vault="$1" state="$2" ticket="$3"
  local summary
  assert_file_contains "${vault}/Boards/Task Board.md" "Tickets/${ticket}\|.*status::in-progress"
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^closed:$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" 'started from In Progress with action implement'
  assert_file_not_contains "${vault}/Tickets/${ticket}.md" 'finished with result'
  assert_file_not_contains "${vault}/Tickets/${ticket}.md" 'Blocked'
  summary="$(find "${state}/runs/${ticket}" -name summary.edn -print | sort | tail -n 1)"
  [[ -n "${summary}" ]] || fail "expected a summary for ${ticket}"
  assert_file_contains "${summary}" ':status :interrupted'
  assert_file_contains "${summary}" ':reason "lock ownership lost before lifecycle commit"'
}

test_lifecycle_commit_only_by_lock_owner() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_lock_takeover_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-9101|BOXP-9101: taken over]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-9102|BOXP-9102: lock removed]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-9103|BOXP-9103: owner]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-9101 in-progress codex
  write_ticket "${vault}" BOXP-9102 in-progress codex
  write_ticket "${vault}" BOXP-9103 in-progress codex

  PATH="${bin}:$PATH" FAKE_STATE="${state}" FAKE_TAKEOVER="BOXP-9101=replace,BOXP-9102=remove" \
    CODEX_TASK_BOARD_OWNER_ID=runner-a CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=runner-a-1 \
    run_tick "${vault}" "${state}" env >"${tmp}/tick.out" 2>&1 || {
      cat "${tmp}/tick.out" >&2
      fail "tick failed"
    }

  # R2-R4: the run that lost its lock neither completes nor touches the new owner's lock.
  assert_lock_lost_run_left_ticket_alone "${vault}" "${state}" BOXP-9101
  assert_file_contains "${state}/locks/BOXP-9101.edn" ':owner-id "runner-b"'
  assert_file_contains "${state}/locks/BOXP-9101.edn" ':run-id "runner-b-run"'
  assert_lock_lost_run_left_ticket_alone "${vault}" "${state}" BOXP-9102
  [[ ! -e "${state}/locks/BOXP-9102.edn" ]] || fail "expected no lock to be re-created for BOXP-9102"
  assert_file_contains "${tmp}/tick.out" 'lock ownership lost before lifecycle commit: BOXP-9101'
  # R1: the owner finishes as before.
  assert_file_contains "${vault}/Tickets/BOXP-9103.md" '^status: done$'
  assert_file_contains "${vault}/Tickets/BOXP-9103.md" 'finished with result done'
  assert_file_contains "${vault}/Boards/Task Board.md" 'Tickets/BOXP-9103\|.*status::done'
  assert_run_summary_contains "${state}" BOXP-9103 ':status :succeeded'
  [[ ! -e "${state}/locks/BOXP-9103.edn" ]] || fail "expected the owner to release its lock"
  rm -rf "${tmp}"
}

# R5: a failure after losing the lock does not move the card to Blocked either.
test_lock_lost_failure_does_not_block() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_lock_takeover_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-9104|BOXP-9104: taken over then failed]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-9104 in-progress codex

  PATH="${bin}:$PATH" FAKE_STATE="${state}" FAKE_TAKEOVER="BOXP-9104=replace" \
    CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
    CODEX_TASK_BOARD_OWNER_ID=runner-a CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=runner-a-1 \
    run_tick "${vault}" "${state}" env >"${tmp}/tick.out" 2>&1 || {
      cat "${tmp}/tick.out" >&2
      fail "tick failed"
    }

  assert_lock_lost_run_left_ticket_alone "${vault}" "${state}" BOXP-9104
  assert_file_contains "${state}/locks/BOXP-9104.edn" ':owner-id "runner-b"'
  rm -rf "${tmp}"
}

# Start `loop` in the background with the given owner / instance and wait until
# the lock for the ticket exists. Sets LOOP_PID (the loop must be a child of the
# calling shell so `wait` works; do not call this inside a subshell).
LOOP_PID=""
start_loop_with_lock() {
  local vault="$1" state="$2" ticket="$3" output="$4" bin="$5"
  shift 5
  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=old-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=old-instance \
    CODEX_TASK_BOARD_POLL_SECONDS=60 \
    "$@" bb "${RUNNER}" loop >"${output}" 2>&1 &
  LOOP_PID=$!
  for _ in $(seq 1 200); do
    [[ -e "${state}/locks/${ticket}.edn" ]] && break
    sleep 0.1
  done
  if [[ ! -e "${state}/locks/${ticket}.edn" ]]; then
    kill -KILL "${LOOP_PID}" 2>/dev/null || true
    wait "${LOOP_PID}" 2>/dev/null || true
    fail "expected loop runner to lock ${ticket}"
  fi
}

wait_for_file() {
  local file="$1"
  for _ in $(seq 1 200); do
    [[ -s "${file}" ]] && return 0
    sleep 0.1
  done
  fail "expected ${file} to appear"
}

assert_process_stopped() {
  local pid="$1" what="$2" state
  if kill -0 "${pid}" 2>/dev/null; then
    # An orphan can remain as a zombie until PID 1 reaps it; a zombie is not running.
    state="$(ps -o stat= -p "${pid}" 2>/dev/null | tr -d '[:space:]' || true)"
    [[ "${state}" == Z* ]] || fail "expected ${what} ${pid} to be stopped (state=${state:-unknown})"
  fi
}

test_sigterm_stops_in_flight_agent_and_keeps_lock_for_next_owner() {
  local tmp vault state bin output child_pid_file child_pid pid started elapsed summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  output="${tmp}/runner.out"
  child_pid_file="${tmp}/child.pid"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-301|BOXP-301: shutdown in flight]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-301 in-progress fable

  start_loop_with_lock "${vault}" "${state}" BOXP-301 "${output}" "${bin}" \
    env CLAUDE_FAKE_CHILD_PID_FILE="${child_pid_file}" CLAUDE_FAKE_CHILD_SLEEP=120
  pid="${LOOP_PID}"
  wait_for_file "${child_pid_file}"
  child_pid="$(cat "${child_pid_file}")"

  started="$(date +%s)"
  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true
  elapsed=$(($(date +%s) - started))
  [[ "${elapsed}" -lt 15 ]] || fail "expected SIGTERM shutdown with a cooperative agent to finish quickly, took ${elapsed}s"

  # The agent and its child received TERM through the process group.
  assert_process_stopped "${child_pid}" "agent child"
  assert_file_contains "${output}" 'shutdown: signalling TERM to 1 in-flight agent process group'
  assert_file_contains "${output}" 'shutdown: in-flight agents stopped'
  assert_file_contains "${output}" 'shutdown: in-flight card processing finalized'
  assert_file_contains "${output}" 'interrupted by planned workspace shutdown; lock kept for the next owner'
  assert_file_not_contains "${output}" 'did not exit within grace'

  # Marker written, lock kept, run recorded as interrupted by the terminating side.
  assert_file_contains "${state}/terminating-owners/old-pod.edn" ':instance-id "old-instance"'
  [[ -e "${state}/locks/BOXP-301.edn" ]] || fail "expected the lock to stay for the next owner after planned shutdown"
  summary="$(find "${state}/runs/BOXP-301" -name summary.edn -print | sort | head -n 1)"
  assert_file_contains "${summary}" ':status :interrupted'
  assert_file_contains "${summary}" ':reason "planned workspace shutdown"'
  assert_file_contains "${summary}" ':agent-exit-code'

  # No lane / frontmatter / blocked transition from the dying runner.
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-301\|BOXP-301: shutdown in flight\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^assignee: fable$'
  assert_file_not_contains "${vault}/Tickets/BOXP-301.md" 'finished with result'
  assert_file_not_contains "${vault}/Tickets/BOXP-301.md" 'Blocked transition recorded'

  # The next owner recovers exactly once through the marker and re-runs the ticket.
  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    run_tick "${vault}" "${state}" env >/tmp/task-board-shutdown-next-owner.out
  assert_file_contains "${summary}" ':status :interrupted'
  assert_file_contains "${summary}" ':shutdown \{'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" 'marked interrupted after planned workspace shutdown of owner old-pod'
  [[ "$(grep -c 'marked interrupted' "${vault}/Tickets/BOXP-301.md")" == 1 ]] || fail "expected a single interrupted note"
  [[ ! -e "${state}/terminating-owners/old-pod.edn" ]] || fail "expected the recovered marker to be removed"
  [[ "$(find "${state}/runs/BOXP-301" -mindepth 1 -maxdepth 1 -type d | wc -l)" == 2 ]] || fail "expected exactly one replacement run"
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^status: done$'
  [[ ! -e "${state}/locks/BOXP-301.edn" ]] || fail "expected the replacement run to release its lock"
}

test_sigterm_kills_term_resistant_agent_within_grace() {
  local tmp vault state bin output child_pid_file child_pid pid started elapsed summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  output="${tmp}/runner.out"
  child_pid_file="${tmp}/child.pid"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-302|BOXP-302: resistant agent]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-302 in-progress fable

  start_loop_with_lock "${vault}" "${state}" BOXP-302 "${output}" "${bin}" \
    env CLAUDE_FAKE_IGNORES_TERM=true CLAUDE_FAKE_CHILD_IGNORES_TERM=true \
    CLAUDE_FAKE_CHILD_PID_FILE="${child_pid_file}" CLAUDE_FAKE_CHILD_SLEEP=120 \
    CODEX_TASK_BOARD_SHUTDOWN_AGENT_GRACE_SECONDS=2
  pid="${LOOP_PID}"
  wait_for_file "${child_pid_file}"
  child_pid="$(cat "${child_pid_file}")"

  started="$(date +%s)"
  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true
  elapsed=$(($(date +%s) - started))
  [[ "${elapsed}" -ge 2 && "${elapsed}" -lt 15 ]] || fail "expected bounded shutdown wait (2s grace) then KILL, took ${elapsed}s"

  assert_process_stopped "${child_pid}" "TERM-resistant agent child"
  assert_file_contains "${output}" 'did not exit within grace; sending KILL'
  assert_file_contains "${output}" 'shutdown: in-flight agents stopped'
  [[ -e "${state}/locks/BOXP-302.edn" ]] || fail "expected the lock to stay for the next owner"
  summary="$(find "${state}/runs/BOXP-302" -name summary.edn -print | sort | head -n 1)"
  assert_file_contains "${summary}" ':status :interrupted'
  assert_file_contains "${vault}/Tickets/BOXP-302.md" '^status: in-progress$'
}

test_expired_foreign_shutdown_marker_is_retired() {
  local tmp vault state old_requested fresh_requested
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  old_requested="$(date -u -d '-2 hours' +%Y-%m-%dT%H:%M:%SZ)"
  fresh_requested="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  mkdir -p "${state}/terminating-owners" "${state}/owners"
  write_board "${vault}" ""
  cat >"${state}/terminating-owners/gone-pod.edn" <<EOF
{:owner-id "gone-pod" :instance-id "gone-instance" :host "gone-pod" :requested-at "${old_requested}"}
EOF
  cat >"${state}/owners/gone-pod.edn" <<EOF
{:owner-id "gone-pod" :instance-id "gone-instance" :status :terminating :host "gone-pod" :shutdown-requested-at "${old_requested}"}
EOF
  cat >"${state}/terminating-owners/recent-pod.edn" <<EOF
{:owner-id "recent-pod" :instance-id "recent-instance" :host "recent-pod" :requested-at "${fresh_requested}"}
EOF

  CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    run_tick "${vault}" "${state}" env >/tmp/task-board-expired-marker.out

  [[ ! -e "${state}/terminating-owners/gone-pod.edn" ]] || fail "expected the expired foreign marker to be retired"
  assert_file_contains "${state}/owners/gone-pod.edn" ':status :terminated'
  [[ -e "${state}/terminating-owners/recent-pod.edn" ]] || fail "expected a recent foreign marker to remain for a later scan"
}

test_sigterm_writes_shutdown_marker_without_prestop() {
  local tmp vault state output pid marker
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  output="${tmp}/runner.out"
  marker="${state}/terminating-owners/old-pod.edn"
  write_board "${vault}" ""

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=old-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=old-instance \
    CODEX_TASK_BOARD_POLL_SECONDS=60 \
    bb "${RUNNER}" loop >"${output}" 2>&1 &
  pid=$!

  for _ in $(seq 1 50); do
    [[ -e "${state}/owners/old-pod.edn" ]] && break
    sleep 0.1
  done
  if [[ ! -e "${state}/owners/old-pod.edn" ]]; then
    kill -KILL "${pid}" 2>/dev/null || true
    wait "${pid}" 2>/dev/null || true
    fail "expected loop runner to activate old-pod owner"
  fi

  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true

  [[ -e "${marker}" ]] || fail "expected SIGTERM shutdown hook to write owner marker"
  assert_file_contains "${marker}" ':owner-id "old-pod"'
  assert_file_contains "${marker}" ':instance-id "old-instance"'
  assert_file_contains "${output}" 'prepared shutdown for owner old-pod, instance=old-instance'
}

test_one_shot_tick_does_not_replace_loop_owner_instance() {
  local tmp vault state output pid marker
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  output="${tmp}/runner.out"
  marker="${state}/terminating-owners/pod-x.edn"
  write_board "${vault}" ""

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=pod-x \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=loop-instance \
    CODEX_TASK_BOARD_POLL_SECONDS=60 \
    bb "${RUNNER}" loop >"${output}" 2>&1 &
  pid=$!

  for _attempt in $(seq 1 50); do
    [[ -e "${state}/owners/pod-x.edn" ]] && break
    sleep 0.1
  done
  if [[ ! -e "${state}/owners/pod-x.edn" ]]; then
    kill -KILL "${pid}" 2>/dev/null || true
    wait "${pid}" 2>/dev/null || true
    fail "expected loop runner to register its owner instance"
  fi

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=pod-x \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=tick-instance \
    bb "${RUNNER}" tick >/tmp/task-board-owner-one-shot-tick.out
  assert_file_contains "${state}/owners/pod-x.edn" ':instance-id "loop-instance"'
  assert_file_not_contains "${state}/owners/pod-x.edn" ':instance-id "tick-instance"'

  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true
  [[ -e "${marker}" ]] || fail "expected loop shutdown to create an owner marker"
  assert_file_contains "${marker}" ':instance-id "loop-instance"'
  assert_file_not_contains "${marker}" ':instance-id "tick-instance"'
}

test_current_owner_shutdown_marker_drains_without_recovery() {
  local tmp vault state bin old_run heartbeat start_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260710T000100Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  start_log="${tmp}/starts.log"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-203/${old_run}" "${state}/owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-203|BOXP-203: draining]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-203 in-progress codex
  cat >"${state}/owners/current-pod.edn" <<EOF
{:owner-id "current-pod" :instance-id "current-instance" :host "current-pod" :pid 10 :started-at "${heartbeat}"}
EOF
  cat >"${state}/locks/BOXP-203.edn" <<EOF
{:ticket "BOXP-203" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "current-pod" :owner-instance-id "current-instance" :heartbeat-at "${heartbeat}"}
EOF
  CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=current-pod \
    bb "${RUNNER}" prepare-shutdown >/tmp/task-board-current-prepare.out

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_OWNER_ID=current-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=current-instance \
    CODEX_FAKE_START_LOG="${start_log}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-current-drain.out

  [[ ! -e "${start_log}" ]] || fail "expected draining owner not to start a replacement run"
  [[ -e "${state}/locks/BOXP-203.edn" ]] || fail "expected current owner lock to remain active"
  assert_file_contains /tmp/task-board-current-drain.out 'is draining; not accepting new tickets'
  assert_file_contains "${vault}/Tickets/BOXP-203.md" '^status: in-progress$'
}

test_same_owner_new_instance_recovers_previous_instance() {
  local tmp vault state bin old_run heartbeat start_log output marker pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260710T000150Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  start_log="${tmp}/starts.log"
  output="${tmp}/runner.out"
  marker="${state}/terminating-owners/restarted-pod.edn"
  mkdir -p \
    "${bin}" \
    "${state}/locks" \
    "${state}/runs/BOXP-210/${old_run}" \
    "${state}/terminating-owners" \
    "${state}/owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-210|BOXP-210: container restart]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-210 in-progress codex
  cat >"${state}/owners/restarted-pod.edn" <<EOF
{:owner-id "restarted-pod" :instance-id "old-instance" :status :terminating :host "restarted-pod" :shutdown-requested-at "${heartbeat}"}
EOF
  cat >"${marker}" <<EOF
{:owner-id "restarted-pod" :instance-id "old-instance" :host "restarted-pod" :requested-at "${heartbeat}"}
EOF
  cat >"${state}/locks/BOXP-210.edn" <<EOF
{:ticket "BOXP-210" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "restarted-pod" :owner-instance-id "old-instance" :heartbeat-at "${heartbeat}"}
EOF

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=restarted-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_TASK_BOARD_POLL_SECONDS=1 \
    CODEX_FAKE_START_LOG="${start_log}" \
    bb "${RUNNER}" loop >"${output}" 2>&1 &
  pid=$!

  for _attempt in $(seq 1 100); do
    if [[ -e "${start_log}" ]] && grep -Eq '^status: done$' "${vault}/Tickets/BOXP-210.md"; then
      break
    fi
    sleep 0.1
  done
  if [[ ! -e "${start_log}" ]] || ! grep -Eq '^status: done$' "${vault}/Tickets/BOXP-210.md"; then
    kill -KILL "${pid}" 2>/dev/null || true
    wait "${pid}" 2>/dev/null || true
    fail "expected a new runner instance with the same owner to recover and accept tickets"
  fi

  [[ ! -e "${marker}" ]] || fail "expected the previous instance marker to be consumed"
  assert_file_contains "${state}/owners/restarted-pod.edn" ':instance-id "new-instance"'
  assert_file_contains "${state}/owners/restarted-pod.edn" ':status :active'
  assert_file_contains "${state}/runs/BOXP-210/${old_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${state}/runs/BOXP-210/${old_run}/summary.edn" ':reason "planned workspace shutdown"'

  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true
  assert_file_contains "${marker}" ':instance-id "new-instance"'
}

test_same_owner_new_instance_retires_empty_previous_marker() {
  local tmp vault state bin heartbeat start_log output marker pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  start_log="${tmp}/starts.log"
  output="${tmp}/runner.out"
  marker="${state}/terminating-owners/restarted-empty-pod.edn"
  mkdir -p "${bin}" "${state}/terminating-owners" "${state}/owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-211|BOXP-211: empty container restart]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-211 in-progress codex
  cat >"${state}/owners/restarted-empty-pod.edn" <<EOF
{:owner-id "restarted-empty-pod" :instance-id "old-instance" :status :terminating :host "restarted-empty-pod" :shutdown-requested-at "${heartbeat}"}
EOF
  cat >"${marker}" <<EOF
{:owner-id "restarted-empty-pod" :instance-id "old-instance" :host "restarted-empty-pod" :requested-at "${heartbeat}"}
EOF

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=restarted-empty-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_TASK_BOARD_POLL_SECONDS=1 \
    CODEX_FAKE_START_LOG="${start_log}" \
    bb "${RUNNER}" loop >"${output}" 2>&1 &
  pid=$!

  for _attempt in $(seq 1 100); do
    if [[ -e "${start_log}" ]] && grep -Eq '^status: done$' "${vault}/Tickets/BOXP-211.md"; then
      break
    fi
    sleep 0.1
  done
  if [[ ! -e "${start_log}" ]] || ! grep -Eq '^status: done$' "${vault}/Tickets/BOXP-211.md"; then
    kill -KILL "${pid}" 2>/dev/null || true
    wait "${pid}" 2>/dev/null || true
    fail "expected a new runner instance to retire an empty previous marker and accept tickets"
  fi

  [[ ! -e "${marker}" ]] || fail "expected the empty previous instance marker to be retired"
  assert_file_contains "${state}/owners/restarted-empty-pod.edn" ':instance-id "new-instance"'
  assert_file_contains "${state}/owners/restarted-empty-pod.edn" ':status :active'
  assert_file_not_contains "${output}" 'is draining; not accepting new tickets'

  kill -TERM "${pid}"
  wait "${pid}" 2>/dev/null || true
  assert_file_contains "${marker}" ':instance-id "new-instance"'
}

test_mismatched_shutdown_marker_does_not_recover_fresh_lock() {
  local tmp vault state bin old_run heartbeat start_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260710T000200Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  start_log="${tmp}/starts.log"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-204/${old_run}" "${state}/terminating-owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-204|BOXP-204: mismatched owner]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-204 in-progress codex
  cat >"${state}/locks/BOXP-204.edn" <<EOF
{:ticket "BOXP-204" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "still-active" :heartbeat-at "${heartbeat}"}
EOF
  cat >"${state}/terminating-owners/old-pod.edn" <<EOF
{:owner-id "old-pod" :instance-id "different-instance" :host "old-pod" :requested-at "${heartbeat}"}
EOF

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_FAKE_START_LOG="${start_log}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-mismatched-owner.out

  [[ ! -e "${start_log}" ]] || fail "expected mismatched marker not to start a replacement run"
  [[ -e "${state}/locks/BOXP-204.edn" ]] || fail "expected fresh mismatched lock to remain"
  [[ -e "${state}/terminating-owners/old-pod.edn" ]] || fail "expected unmatched marker to remain for a later scan"
  assert_file_not_contains "${vault}/Tickets/BOXP-204.md" 'marked interrupted'
  assert_file_contains "${vault}/Tickets/BOXP-204.md" '^status: in-progress$'
}

test_shutdown_marker_waits_for_late_matching_lock() {
  local tmp vault state old_run heartbeat marker owner_state
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  old_run="20260710T000300Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  marker="${state}/terminating-owners/old-pod.edn"
  owner_state="${state}/owners/old-pod.edn"
  mkdir -p "${state}/locks" "${state}/runs/BOXP-206/${old_run}" "${state}/terminating-owners" "${state}/owners"
  write_board "${vault}" ""
  cat >"${marker}" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :host "old-pod" :requested-at "${heartbeat}"}
EOF
  cat >"${owner_state}" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :host "old-pod" :pid 10 :started-at "${heartbeat}"}
EOF

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    bb "${RUNNER}" recover >/tmp/task-board-marker-before-lock.out

  [[ -e "${marker}" ]] || fail "expected marker without a matching lock to survive recovery"
  [[ -e "${owner_state}" ]] || fail "expected owner state to remain with an unmatched marker"
  cat >"${state}/locks/BOXP-206.edn" <<EOF
{:ticket "BOXP-206" :run-id "${old_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "${heartbeat}"}
EOF

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    bb "${RUNNER}" recover >/tmp/task-board-marker-after-lock.out

  [[ ! -e "${state}/locks/BOXP-206.edn" ]] || fail "expected late matching lock to be recovered"
  [[ ! -e "${marker}" ]] || fail "expected consumed marker to be removed"
  [[ -e "${owner_state}" ]] || fail "expected recovered owner state to remain as a termination tombstone"
  assert_file_contains "${owner_state}" ':status :terminated'
  assert_file_contains "${owner_state}" ':instance-id "old-instance"'
  assert_file_contains "${state}/runs/BOXP-206/${old_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${state}/runs/BOXP-206/${old_run}/summary.edn" ':reason "planned workspace shutdown"'
}

test_shutdown_marker_survives_late_second_lock() {
  local tmp vault state first_run late_run heartbeat marker owner_state signal recover_pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  first_run="20260710T000400Z"
  late_run="20260710T000401Z"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  marker="${state}/terminating-owners/old-pod.edn"
  owner_state="${state}/owners/old-pod.edn"
  signal="${tmp}/before-marker-delete"
  mkdir -p \
    "${state}/locks" \
    "${state}/runs/BOXP-207/${first_run}" \
    "${state}/runs/BOXP-208/${late_run}" \
    "${state}/terminating-owners" \
    "${state}/owners"
  write_board "${vault}" ""
  cat >"${marker}" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :host "old-pod" :requested-at "${heartbeat}"}
EOF
  cat >"${owner_state}" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :host "old-pod" :pid 10 :started-at "${heartbeat}"}
EOF
  cat >"${state}/locks/BOXP-207.edn" <<EOF
{:ticket "BOXP-207" :run-id "${first_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "${heartbeat}"}
EOF

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    CODEX_TASK_BOARD_TEST_BEFORE_MARKER_DELETE_SIGNAL="${signal}" \
    CODEX_TASK_BOARD_TEST_BEFORE_MARKER_DELETE_MILLIS=1500 \
    bb "${RUNNER}" recover >/tmp/task-board-marker-late-second.out 2>&1 &
  recover_pid=$!

  for _attempt in $(seq 1 50); do
    [[ -e "${signal}" ]] && break
    sleep 0.1
  done
  if [[ ! -e "${signal}" ]]; then
    kill -KILL "${recover_pid}" 2>/dev/null || true
    wait "${recover_pid}" 2>/dev/null || true
    fail "expected recovery to pause before deleting a consumed marker"
  fi
  cat >"${state}/locks/BOXP-208.edn" <<EOF
{:ticket "BOXP-208" :run-id "${late_run}" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "${heartbeat}"}
EOF
  wait "${recover_pid}"

  [[ ! -e "${state}/locks/BOXP-207.edn" ]] || fail "expected the first matching lock to be recovered"
  [[ -e "${state}/locks/BOXP-208.edn" ]] || fail "expected the late lock to remain for the next scan"
  [[ -e "${marker}" ]] || fail "expected a marker with a late second lock to be retained"
  [[ -e "${owner_state}" ]] || fail "expected owner state to remain while a matching lock exists"
  assert_file_contains "${state}/runs/BOXP-207/${first_run}/summary.edn" ':status :interrupted'

  CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=new-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=new-instance \
    bb "${RUNNER}" recover >/tmp/task-board-marker-late-second-retry.out

  [[ ! -e "${state}/locks/BOXP-208.edn" ]] || fail "expected the late lock to be recovered on the next scan"
  [[ ! -e "${marker}" ]] || fail "expected marker removal after all matching locks were recovered"
  [[ -e "${owner_state}" ]] || fail "expected owner termination tombstone after all matching locks were recovered"
  assert_file_contains "${owner_state}" ':status :terminated'
  assert_file_contains "${owner_state}" ':instance-id "old-instance"'
  assert_file_contains "${state}/runs/BOXP-208/${late_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${state}/runs/BOXP-208/${late_run}/summary.edn" ':reason "planned workspace shutdown"'
}

test_terminated_owner_cannot_create_lock_after_marker_cleanup() {
  local tmp vault state bin start_log heartbeat
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  start_log="${tmp}/starts.log"
  heartbeat="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  mkdir -p "${bin}" "${state}/owners"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-209|BOXP-209: retired owner]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-209 in-progress codex
  cat >"${state}/owners/old-pod.edn" <<EOF
{:owner-id "old-pod" :instance-id "old-instance" :status :terminated :host "old-pod" :terminated-at "${heartbeat}"}
EOF

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_OWNER_ID=old-pod \
    CODEX_TASK_BOARD_RUNNER_INSTANCE_ID=old-instance \
    CODEX_FAKE_START_LOG="${start_log}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-terminated-owner.out

  [[ ! -e "${start_log}" ]] || fail "expected a terminated owner not to start an agent"
  [[ ! -e "${state}/locks/BOXP-209.edn" ]] || fail "expected a terminated owner not to create a lock"
  assert_file_contains /tmp/task-board-terminated-owner.out 'is draining; not accepting new tickets'
  assert_file_contains "${vault}/Tickets/BOXP-209.md" '^status: in-progress$'
}

test_review_without_pr_is_blocked() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-301|BOXP-301: review]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-301 in-progress codex

  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review.out

  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^assignee: codex$'
  assert_run_summary_contains "${state}" BOXP-301 ':status :retrying'
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >"${tmp}/retry"
  assert_file_contains "${tmp}/prompt" 'Re-check Notes and PR state'
  assert_file_contains "${tmp}/prompt" 'TASK_BOARD_REVIEW_PR: none if no repository change was made, plus exactly one TASK_BOARD_RESULT marker'
  assert_file_contains "${tmp}/prompt" 'trailing reply to a background notification must not replace this report'
  assert_file_not_contains "${tmp}/prompt" 'Target PR URL: nil'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^status: in-progress$'
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >"${tmp}/exhausted"
  assert_file_contains "${vault}/Boards/Task Board.md" '## Blocked'
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-301\|BOXP-301: review\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" 'reason=PR gate failed; inspect the referenced run artifacts\.'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" 'Blocked transition recorded: ticket=BOXP-301; run='
  assert_file_contains "${vault}/Tickets/BOXP-301.md" 'action=implement; at=.*category=pr-gate-pr-url'
  assert_file_contains "${vault}/Tickets/BOXP-301.md" 'inspect run artifacts: .*/summary\.edn, .*/last-message\.md, .*/events\.jsonl, .*/stderr\.log'
  assert_file_not_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-301\|BOXP-301: review\]\].*status::ready'

  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-399|BOXP-399: retry succeeds]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-399 in-progress codex boxp/example
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/missing"
  assert_file_contains "${vault}/Tickets/BOXP-399.md" '^status: in-progress$'
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/success"
  assert_file_contains "${vault}/Tickets/BOXP-399.md" '^status: ready$'
  assert_file_not_contains "${state}/state.edn" '"BOXP-399"'
}

test_fable_reported_blocked_is_audited() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-302|BOXP-302: fable blocked]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-302 in-progress fable

  PATH="${bin}:$PATH" CLAUDE_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\napi_key=do-not-expose' run_tick "${vault}" "${state}" env >/tmp/task-board-fable-blocked.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-302\|BOXP-302: fable blocked\]\].*status::blocked'
  assert_file_contains "${vault}/Boards/Task Board.md" 'status::blocked.*assignee::boxp'
  assert_file_contains "${vault}/Tickets/BOXP-302.md" 'category=agent-reported-blocked'
  assert_file_contains "${vault}/Tickets/BOXP-302.md" 'reason=Agent reported blocked; inspect the referenced run artifacts'
  assert_file_not_contains "${vault}/Tickets/BOXP-302.md" 'do-not-expose'
  assert_file_contains "${vault}/Tickets/BOXP-302.md" 'inspect run artifacts:'
  assert_run_summary_contains "${state}" BOXP-302 ':status :blocked'
}

test_blocker_note_failure_keeps_current_lane() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-303|BOXP-303: notes failure]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-303 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_BLOCKER_NOTE=true CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >/tmp/task-board-blocker-note-failure.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-303\|BOXP-303: notes failure\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-303.md" '^status: in-progress$'
  assert_file_not_contains "${vault}/Tickets/BOXP-303.md" 'Blocked transition recorded:'
  assert_run_summary_contains "${state}" BOXP-303 ':status :blocker-note-failed'
  assert_file_contains /tmp/task-board-blocker-note-failure.out 'blocked transition withheld'
}

test_runner_internal_error_is_audited() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-304|BOXP-304: runner error]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-304 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true run_tick "${vault}" "${state}" env >/tmp/task-board-runner-internal-error.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-304\|BOXP-304: runner error\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-304.md" 'category=runner-internal-error'
  assert_file_contains "${vault}/Tickets/BOXP-304.md" 'reason=Runner internal error; inspect the referenced run artifacts'
  assert_file_not_contains "${vault}/Tickets/BOXP-304.md" 'super-secret-token'
  assert_file_contains "${vault}/Tickets/BOXP-304.md" 'inspect run artifacts:'
  assert_run_summary_contains "${state}" BOXP-304 ':status :blocked'
}

test_blocker_reason_redacts_github_pat_and_spaced_api_key() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-305|BOXP-305: credential redaction]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-305 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
    CODEX_TASK_BOARD_TEST_RUNNER_EXCEPTION_MESSAGE='GitHub API failed: github_pat_abcdefghijklmnopqrstuvwxyz123456 API key: spaced-secret-value' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-blocker-credential-redaction.out

  assert_file_contains "${vault}/Tickets/BOXP-305.md" 'reason=Runner internal error; inspect the referenced run artifacts'
  assert_file_not_contains "${vault}/Tickets/BOXP-305.md" 'abcdefghijklmnopqrstuvwxyz123456'
  assert_file_not_contains "${vault}/Tickets/BOXP-305.md" 'spaced-secret-value'
}

test_blocker_note_failure_restores_original_lane() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-306|BOXP-306: restore ready]] #ticket status::ready"
  write_ticket "${vault}" BOXP-306 ready codex
  bb "${HELPER}" update BOXP-306 --vault "${vault}" --lane Ready >/dev/null

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_BLOCKER_NOTE=true CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >/tmp/task-board-blocker-note-restore.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-306\|BOXP-306: test ticket\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-306.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-306.md" '^assignee: codex$'
}

test_blocked_state_failure_records_a_single_audit_note_and_restores_lane() {
  local tmp vault state bin note_count
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-307|BOXP-307: state failure]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-307 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >/tmp/task-board-blocked-state-failure.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-307\|BOXP-307: state failure\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-307.md" '^status: in-progress$'
  note_count="$(grep -c 'Blocked transition recorded: ticket=BOXP-307;' "${vault}/Tickets/BOXP-307.md")"
  [[ "${note_count}" -eq 1 ]] || fail "expected one blocked audit note, got ${note_count}"
  assert_run_summary_contains "${state}" BOXP-307 ':status :succeeded'
  summary="$(find "${state}/runs/BOXP-307" -name summary.edn -print | sort | tail -n 1)"
  assert_file_not_contains "${summary}" ':status :blocked'
  assert_file_contains /tmp/task-board-blocked-state-failure.out 'blocked transition state update failed'
}

test_nonretryable_pr_gate_blocked_state_failure_keeps_summary_consistent() {
  local tmp vault state bin summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-308|BOXP-308: nonretryable gate state failure]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-308 in-progress codex

  # A zero retry limit exhausts the :pr-url gate immediately.
  # The forced Blocked-state failure must restore the ticket while
  # keeping the provisional succeeded summary, rather than persisting :blocked.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=0 \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-nonretryable-gate-state-failure.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-308\|BOXP-308: nonretryable gate state failure\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-308.md" '^status: in-progress$'
  summary="$(find "${state}/runs/BOXP-308" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':status :succeeded'
  assert_file_not_contains "${summary}" ':status :blocked'
  assert_file_contains /tmp/task-board-nonretryable-gate-state-failure.out 'blocked transition state update failed'
}

test_review_with_pr_url_is_noted() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-401|BOXP-401: review pr]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-401 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=1 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-pr.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-401\|BOXP-401: review pr\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-401.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-401.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-401.md" 'PR: https://github.com/boxp/example/pull/123'
  assert_file_contains "${vault}/Tickets/BOXP-401.md" 'Review gates passed'
}

test_review_without_repo_marker_skips_pr_gates() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-402|BOXP-402: no repo review]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-402 in-progress codex

  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-none.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-402\|BOXP-402: no repo review\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-402.md" '^status: ready$'
  # A skipped gate (no PR to check) must not be counted as a pass.
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["all" "skip"\] 1'
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["pr-url" "skip"\] 1'
  if grep -q '\["all" "pass"\]' "${state}/ai-ops/ledger-stats.edn"; then
    fail "review-none gate must not be counted as pass"
  fi
}

test_review_with_conflict_is_blocked() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-403|BOXP-403: conflict]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-403 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_MERGE_STATE=DIRTY CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-conflict.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-403\|BOXP-403: conflict\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-403.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-403.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-403.md" 'Review gate failed \(conflict\)'
  assert_file_contains "${vault}/Tickets/BOXP-403.md" 'Retrying with Codex instruction 1/2'
  assert_run_summary_contains "${state}" BOXP-403 ':gate :conflict'
  assert_run_summary_contains "${state}" BOXP-403 ':status :retrying'
}

# BOXP-887: only a refused login, missing access or a missing PR stops for the Owner;
# any other unreadable PR state goes back to the assignee within the retry limit.
test_pr_gate_api_failure_is_audited() {
  local tmp vault state bin kind text lane summary
  while IFS='|' read -r kind text lane; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    make_fake_gh "${bin}"
    write_board "${vault}" "- [ ] [[Tickets/BOXP-417|BOXP-417: pr api failure]] #ticket status::in-progress"
    write_ticket "${vault}" BOXP-417 in-progress codex boxp/example

    PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 GH_FAKE_FAIL=true GH_FAKE_FAIL_TEXT="${text}" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >"${tmp}/out"

    assert_file_contains "${vault}/Boards/Task Board.md" "\[\[Tickets/BOXP-417\|BOXP-417: pr api failure\]\].*status::${lane}"
    if [[ "${lane}" == blocked ]]; then
      assert_file_contains "${vault}/Tickets/BOXP-417.md" 'category=pr-gate-pr-gate'
      assert_file_contains "${vault}/Tickets/BOXP-417.md" 'reason='
      assert_file_contains "${vault}/Tickets/BOXP-417.md" 'inspect run artifacts:'
    else
      assert_file_contains "${vault}/Tickets/BOXP-417.md" 'Retrying with Codex instruction 1/2'
      assert_run_summary_contains "${state}" BOXP-417 ':status :retrying'
    fi
    assert_run_summary_contains "${state}" BOXP-417 ':gate :pr-gate'
    assert_run_summary_contains "${state}" BOXP-417 ":gate-failure-code \"${kind}\""
    summary="$(find "${state}/runs/BOXP-417" -name summary.edn -print | sort | tail -n 1)"
    assert_file_not_contains "${summary}" 'super-secret-token'
    assert_file_not_contains "${vault}/Tickets/BOXP-417.md" 'super-secret-token'
    assert_file_not_contains "${tmp}/out" 'super-secret-token'
  done <<'CASES'
unknown|gh api failed: token=super-secret-token|in-progress
auth|HTTP 401: Bad credentials token=super-secret-token|blocked
CASES
}

test_fable_review_gate_retry_keeps_fable_assignee() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-416|BOXP-416: fable conflict]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-416 in-progress fable boxp/example

  PATH="${bin}:$PATH" GH_FAKE_MERGE_STATE=DIRTY CLAUDE_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-fable-review-conflict.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-416\|BOXP-416: fable conflict\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-416.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-416.md" '^assignee: fable$'
  assert_file_contains "${vault}/Tickets/BOXP-416.md" 'Retrying with Codex instruction 1/2'
  assert_run_summary_contains "${state}" BOXP-416 ':agent "fable"'
  assert_file_contains "${state}/state.edn" ':agent "fable"'
}

test_review_with_ci_failure_is_blocked() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-404|BOXP-404: ci fail]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-404 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-ci.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-404\|BOXP-404: ci fail\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-404.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-404.md" 'Review gate failed \(ci\)'
  assert_file_contains "${vault}/Tickets/BOXP-404.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-404.md" 'unit=FAILURE'
}

review_severity_setup() {
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-405|BOXP-405: review issue]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-405 in-progress codex boxp/example
}

review_severity_tick() {
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >"${tmp}/tick.out"
}

assert_no_review_budget() {
  if [[ -f "${state}/gate-failure-budget.edn" ]]; then
    assert_file_contains "${state}/gate-failure-budget.edn" ':failures \{\}'
  fi
  if [[ -f "${state}/state.edn" ]]; then
    assert_file_not_contains "${state}/state.edn" ':pr-gate-retries'
  fi
}

test_review_with_codex_review_issue_is_blocked() {
  local tmp vault state bin
  review_severity_setup
  CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\n- missing regression test' review_severity_tick
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-405: review issue.*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'Review gate failed \(codex-review\)'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'category=codex-review-invalid-output'
  assert_file_not_contains "${vault}/Tickets/BOXP-405.md" 'missing regression test'
  assert_no_review_budget
}

# BOXP-775: the direct review-findings suite runs as a runner case so CI covers it
# without editing the workflow file (the merge token cannot update workflows).
test_review_findings_direct_suite() {
  bb "${ROOT_DIR}/tests/codex-workspace/task-board-review-findings-test.bb"
}

# BOXP-621: P0 takes the same blocking path (retry, one budget failure); that P0 is
# blocking like P1 is pinned in task-board-runner-boundary-test.bb.
test_review_p1_finding_retries_and_consumes_budget() {
  local tmp vault state bin artifact
  review_severity_setup
  CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | src/a.clj:10 | nil deref on empty input' review_severity_tick
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'Retrying with Codex instruction 1/2'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'category=codex-review-findings'
  # BOXP-775: the ticket keeps a one-line sanitized summary (marker, severity,
  # location, impact, retry state), never the raw codex output.
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'review-findings:[0-9a-f]{12} レビュー未解決所見 PR https://github.com/boxp/example/pull/123'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '\[P1\] src/a.clj:10 — nil deref on empty input; 再試行 1/2'
  [[ "$(grep -c 'review-findings:' "${vault}/Tickets/BOXP-405.md")" == 1 ]] || fail "expected one review findings line"
  assert_file_not_contains "${vault}/Tickets/BOXP-405.md" 'CODEX_REVIEW_FINDING'
  artifact="$(find "${state}/runs/BOXP-405" -name codex-review-boxp__example-123-blocking.md -print -quit)"
  assert_file_contains "${artifact}" 'nil deref on empty input'
  assert_file_contains "${state}/gate-failure-budget.edn" 'BOXP-405'
  [[ "$(grep -o ':class "review-findings"' "${state}/gate-failure-budget.edn" | wc -l)" == 1 ]] || fail "expected one budget failure"
}

test_review_p2_only_passes_without_budget() {
  local tmp vault state bin
  review_severity_setup
  CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | improve wording\nCODEX_REVIEW_FINDING: P3 | x | rename\nCODEX_REVIEW_FINDING: nit | x | cleanup' review_severity_tick
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-405: review issue.*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'Review gates passed'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'Non-blocking low-priority review findings \(P2/P3/nit\): 3'
  assert_file_not_contains "${vault}/Tickets/BOXP-405.md" 'improve wording'
  assert_run_summary_contains "${state}" BOXP-405 ':low-priority-findings'
  assert_no_review_budget
}

test_review_mixed_findings_retry_targets_only_blocking() {
  local tmp vault state bin artifact
  review_severity_setup
  CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | real defect\nCODEX_REVIEW_FINDING: P2 | x | optional wording' review_severity_tick
  artifact="$(find "${state}/runs/BOXP-405" -name codex-review-boxp__example-123-blocking.md -print -quit)"
  assert_file_contains "${artifact}" 'real defect'
  assert_file_not_contains "${artifact}" 'optional wording'
  CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: clean' review_severity_tick
  # The log holds the worker prompt and then the PR gate review prompt.
  sed '/^CODEX_REVIEW_GATE$/,$d' "${tmp}/prompt" >"${tmp}/worker-prompt"
  sed -n '/^CODEX_REVIEW_GATE$/,$p' "${tmp}/prompt" >"${tmp}/review-prompt"
  assert_file_contains "${tmp}/worker-prompt" 'Severity policy \(BOXP-377\)'
  assert_file_contains "${tmp}/worker-prompt" 'codex-review-boxp__example-123-blocking.md'
  assert_file_not_contains "${tmp}/worker-prompt" 'optional wording'
  # BOXP-935: the re-review itself receives every earlier finding, P2 included. An ASCII
  # word the same prompt does not otherwise contain (the location `x`) becomes ▇, words
  # the prompt already holds stay (BOXP-952 plan Y).
  assert_file_contains "${tmp}/review-prompt" '^- H2 \[P2\] ▇ — optional wording$'
}

# BOXP-621: every invalid review output takes the same path (blocked, reason name only,
# no budget). These two cases keep that wiring; the other inputs (unstructured lines
# next to P1/P2/clean, a finding without severity or location, two result markers) are
# pinned per input in task-board-runner-boundary-test.bb.
test_review_unknown_severity_output_stops() {
  local tmp vault state bin message
  for message in $'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P9 | x | y' 'no marker'; do
    review_severity_setup
    CODEX_FAKE_REVIEW_MESSAGE="${message}" review_severity_tick
    assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: blocked$'
    assert_file_contains "${vault}/Tickets/BOXP-405.md" 'category=codex-review-invalid-output'
    assert_no_review_budget
  done
}

test_review_same_p1_retry_count_survives_p2_changes() {
  local tmp vault state bin count i message
  review_severity_setup
  for count in 1 2 3; do
    message=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | real defect'
    for ((i = 1; i <= count; i++)); do
      message+=$'\nCODEX_REVIEW_FINDING: P2 | x | wording'
    done
    # BOXP-935/BOXP-943: a re-review names every earlier finding Hn exactly once.
    CODEX_FAKE_REVIEW_PRIOR_FROM_PROMPT=1 CODEX_FAKE_REVIEW_MESSAGE="${message}" review_severity_tick
  done
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'Retrying with Codex instruction 2/2'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-405.md" 'category=pr-gate-retry-limit'
}

test_review_with_pr_and_none_marker_checks_pr() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-406|BOXP-406: pr wins]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-406 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nCreated PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-pr-wins.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-406\|BOXP-406: pr wins\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-406.md" 'Review gates passed'
}

test_review_with_multiple_pr_urls_checks_all() {
  local tmp vault state bin summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-410|BOXP-410: multiple prs]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-410 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'Created PRs:\nhttps://github.com/boxp/example/pull/123\nhttps://github.com/boxp/example/pull/456\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-multiple-prs.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-410\|BOXP-410: multiple prs\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-410.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-410.md" 'PR: https://github.com/boxp/example/pull/123, https://github.com/boxp/example/pull/456'
  assert_file_contains "${vault}/Tickets/BOXP-410.md" 'Review gates passed\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-410.md" 'GitHub mergeStateStatus'
  summary="$(find "${state}/runs/BOXP-410" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':checked-pr-urls \["https://github.com/boxp/example/pull/123" "https://github.com/boxp/example/pull/456"\]'
  assert_file_not_contains "${summary}" 'GitHub mergeStateStatus'
}

test_review_with_multiple_pr_urls_blocks_on_second_failure() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-411|BOXP-411: second pr fails]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-411 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_CHECKS_456='[{"name":"integration","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PRs:\nhttps://github.com/boxp/example/pull/123\nhttps://github.com/boxp/example/pull/456\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-multiple-prs-fail.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-411\|BOXP-411: second pr fails\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-411.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-411.md" 'Review gate failed \(ci\)'
  assert_file_contains "${vault}/Tickets/BOXP-411.md" 'https://github.com/boxp/example/pull/456'
  assert_file_contains "${vault}/Tickets/BOXP-411.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-411.md" 'integration=FAILURE'
}

test_review_gate_keeps_lock_heartbeat_active() {
  local tmp vault state bin log before after
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  log="${tmp}/lock-mtime.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-412|BOXP-412: gate heartbeat]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-412 in-progress codex boxp/example

  PATH="${bin}:$PATH" \
    GH_FAKE_LOCK_FILE="${state}/locks/BOXP-412.edn" \
    GH_FAKE_LOCK_MTIME_LOG="${log}" \
    GH_FAKE_PR_VIEW_SLEEP_SECONDS=2 \
    CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-review-gate-heartbeat.out

  read -r before after <"${log}"
  [[ "${after}" -gt "${before}" ]] || fail "expected lock heartbeat to update during PR gate, got ${before} -> ${after}"
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-412\|BOXP-412: gate heartbeat\]\].*status::ready'
}

test_review_gate_passes_codex_model_profile_to_review() {
  local tmp vault state bin log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  log="${tmp}/codex-args.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-413|BOXP-413: review codex config]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-413 in-progress codex boxp/example

  PATH="${bin}:$PATH" \
    CODEX_TASK_BOARD_MODEL=gpt-test \
    CODEX_TASK_BOARD_PROFILE=review-profile \
    CODEX_FAKE_ARG_LOG="${log}" \
    CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-review-codex-config.out

  assert_file_contains "${log}" '--json.*codex-review-boxp__example-123\.md.*--model gpt-test.*--profile review-profile'
  local usage_file
  usage_file="$(find "${state}/runs/BOXP-413" -name codex-review-boxp__example-123-usage.jsonl -print -quit)"
  assert_file_contains "${usage_file}" '"usage_status":"recorded"'
  assert_file_contains "${usage_file}" '"input_tokens":120'
  assert_file_contains "${usage_file}" '"thread_id":"fake-review-thread"'
  # BOXP-1155: the requested model is kept as metadata (no session record here); no review text.
  assert_file_contains "${usage_file}" '"model":"gpt-test"'
  assert_file_contains "${usage_file}" '"schema":"codex-review-usage/v1"'
  assert_file_not_contains "${usage_file}" 'CODEX_REVIEW'
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-413\|BOXP-413: review codex config\]\].*status::ready'
}

# BOXP-1153: without overrides the PR review gate runs gpt-6.1-terra again (BOXP-919
# had switched it to gpt-6.2-sol) and the direct codex run keeps gpt-6.1-terra.
test_review_gate_uses_terra_model_by_default() {
  local tmp vault state bin log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  log="${tmp}/codex-args.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-919|BOXP-919: review terra model]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-919 in-progress codex boxp/example

  PATH="${bin}:$PATH" \
    CODEX_FAKE_ARG_LOG="${log}" \
    CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env -u CODEX_TASK_BOARD_MODEL -u CODEX_TASK_BOARD_PROFILE >/tmp/task-board-review-terra-model.out

  assert_file_contains "${log}" 'codex-review-boxp__example-123\.md.*--model gpt-6\.1-terra'
  assert_file_not_contains "${log}" 'codex-review-boxp__example-123\.md.*--model gpt-6\.2-sol'
  grep -q -- '--model gpt-6\.1-terra' < <(grep -v 'codex-review-' "${log}") ||
    fail "direct codex run must keep gpt-6.1-terra"
  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-919\|BOXP-919: review terra model\]\].*status::ready'
}

test_review_gate_missing_usage_still_passes() {
  local tmp vault state bin usage_file
  review_severity_setup
  CODEX_FAKE_REVIEW_NO_JSON=1 review_severity_tick
  assert_file_contains "${vault}/Tickets/BOXP-405.md" '^status: ready$'
  usage_file="$(find "${state}/runs/BOXP-405" -name codex-review-boxp__example-123-usage.jsonl -print -quit)"
  assert_file_contains "${usage_file}" '"usage_status":"unrecorded"'
}

test_review_with_empty_ci_rollup_times_out() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-407|BOXP-407: no checks yet]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-407 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=1 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 GH_FAKE_CHECKS='[]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-empty-ci.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-407\|BOXP-407: no checks yet\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-407.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-407.md" 'Review gate failed \(ci\)'
  assert_file_contains "${vault}/Tickets/BOXP-407.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-407.md" 'No CI checks have been reported'
}

test_review_with_empty_ci_rollup_passes_for_no_ci_repo() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-450|BOXP-450: no ci repo]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-450 in-progress codex boxp/example

  # Explicit opt-in: repo listed in CODEX_TASK_BOARD_NO_CI_REPOS → empty checks + CLEAN merge passes immediately
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=10 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 CODEX_TASK_BOARD_NO_CI_REPOS='boxp/example' GH_FAKE_CHECKS='[]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-no-ci-repo.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-450\|BOXP-450: no ci repo\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-450.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-450.md" 'Review gates passed\.'
}

test_review_with_empty_ci_rollup_times_out_without_no_ci_opt_in() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-451|BOXP-451: ci timeout]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-451 in-progress codex boxp/example

  # Without opt-in, empty checks with CLEAN merge should time out (not auto-pass)
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=3 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 GH_FAKE_CHECKS='[]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-ci-timeout.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-451\|BOXP-451: ci timeout\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-451.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-451.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-451.md" 'Timed out waiting for PR gates'
}

test_no_ci_repo_requires_clean_merge_state() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-452|BOXP-452: has hooks no ci]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-452 in-progress codex boxp/example

  # NO_CI_REPOS should NOT skip CI when mergeStateStatus=HAS_HOOKS (only CLEAN is allowed)
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=3 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 CODEX_TASK_BOARD_NO_CI_REPOS='boxp/example' GH_FAKE_MERGE_STATE=HAS_HOOKS GH_FAKE_CHECKS='[]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-has-hooks-no-ci.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-452\|BOXP-452: has hooks no ci\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-452.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-452.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-452.md" 'Timed out waiting for PR gates'
}

test_canonical_path_hash_symlink_isolation() {
  local tmp vault real_dir symlink_dir lock_dir
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  real_dir="${tmp}/real-vault"
  symlink_dir="${tmp}/link-vault"
  lock_dir="/tmp/task-board-locks"
  mkdir -p "${real_dir}/Tickets"
  ln -s "${real_dir}" "${symlink_dir}"

  cat >"${real_dir}/Tickets/BOXP-889.md" <<'EOF'
---
id: BOXP-889
type: task
status: in-progress
priority: medium
assignee: codex
repo:
closed:
---

# BOXP-889: symlink test

## Notes
EOF

  rm -f "${lock_dir}"/*BOXP-889* 2>/dev/null || true

  bb "${HELPER}" append-note BOXP-889 --vault "${real_dir}" --source "test" --note "real-path-note"
  bb "${HELPER}" append-note BOXP-889 --vault "${symlink_dir}" --source "test" --note "symlink-path-note"

  grep -q "real-path-note" "${real_dir}/Tickets/BOXP-889.md" ||
    fail "real-path note was not written"
  grep -q "symlink-path-note" "${real_dir}/Tickets/BOXP-889.md" ||
    fail "symlink-path note was not written"

  # With getCanonicalPath, symlink and real path resolve to the same canonical path,
  # producing only one lock file (not two distinct ones as with cross-vault).
  local lock_count
  lock_count="$(find "${lock_dir}" -mindepth 1 -maxdepth 1 -name '*BOXP-889*' 2>/dev/null | wc -l || true)"
  [ "${lock_count}" -eq 1 ] ||
    fail "expected exactly 1 lock file for symlink/real-path (got ${lock_count}): same canonical path must share a lock"
}

test_review_with_draft_pr_is_retried() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/prompts.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-408|BOXP-408: draft pr]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-408 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_IS_DRAFT=true CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-draft.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-408\|BOXP-408: draft pr\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-408.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-408.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-408.md" 'Review gate failed \(mergeability\)'
  assert_file_contains "${vault}/Tickets/BOXP-408.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_contains "${vault}/Tickets/BOXP-408.md" 'Safe diagnostic: .*/pr-gate-diagnostic\.edn \(category=mergeability; detail=The PR is not mergeable yet\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-408.md" 'still a draft'

  PATH="${bin}:$PATH" GH_FAKE_IS_DRAFT=true CODEX_FAKE_PROMPT_LOG="${prompt_log}" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked' run_tick "${vault}" "${state}" env >/tmp/task-board-review-draft-retry-prompt.out

  assert_file_contains "${prompt_log}" 'Pending PR gate retry instruction'
  assert_file_contains "${prompt_log}" 'Target PR URL: https://github.com/boxp/example/pull/123'
  assert_file_contains "${prompt_log}" 'Failed gate: mergeability'
  assert_file_contains "${prompt_log}" 'Failure reason: PR gate failed; inspect the referenced run artifacts\.'
  assert_file_contains "${prompt_log}" 'Safe diagnostic: .*/pr-gate-diagnostic\.edn \(category=mergeability; detail=The PR is not mergeable yet\.'
  assert_file_contains "${prompt_log}" 'Previous run summary: .*/summary.edn'
  assert_file_contains "${prompt_log}" 'Expected completion state: update the same PR'
}

test_review_with_behind_merge_state_times_out() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-409|BOXP-409: behind]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-409 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=1 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 GH_FAKE_MERGE_STATE=BEHIND CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-behind.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-409\|BOXP-409: behind\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-409.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/BOXP-409.md" 'Review gate failed \(mergeability\)'
  assert_file_contains "${vault}/Tickets/BOXP-409.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-409.md" 'mergeStateStatus=BEHIND'
}

test_review_with_merged_pr_skips_gates() {
  local tmp vault state bin prompt_log summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompts.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-420|BOXP-420: merged pr]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-420 in-progress codex boxp/example

  # Merged PRs report mergeStateStatus=UNKNOWN; without the state check the gate
  # would poll until this timeout and fail with gate=mergeability.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=30 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 CODEX_FAKE_PROMPT_LOG="${prompt_log}" GH_FAKE_PR_STATE=MERGED CODEX_FAKE_MESSAGE=$'Merged PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-merged-pr.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-420\|BOXP-420: merged pr\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-420.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-420.md" 'Review gates passed\. Already-merged PR\(s\) skipped gates and codex review: https://github.com/boxp/example/pull/123\.'
  summary="$(find "${state}/runs/BOXP-420" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':ok\? true'
  assert_file_contains "${summary}" ':merged-pr-urls \["https://github.com/boxp/example/pull/123"\]'
  assert_file_contains "${summary}" ':checked-pr-urls \[\]'
  if [[ -f "${prompt_log}" ]] && grep -q '^CODEX_REVIEW_GATE$' "${prompt_log}"; then
    fail "codex review should not run for a merged PR"
  fi
}

test_review_with_none_marker_and_merged_pr_moves_review() {
  local tmp vault state bin summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-421|BOXP-421: none plus merged]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-421 in-progress codex boxp/example

  # BOXP-270 regression: the final message references already-merged PRs and
  # declares TASK_BOARD_REVIEW_PR: none. PR URLs still win over the marker, but
  # merged PRs must not stall the gate until the timeout.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=30 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 GH_FAKE_PR_STATE=MERGED CODEX_FAKE_MESSAGE=$'Deployed https://github.com/boxp/example/pull/123 and https://github.com/boxp/example/pull/456 earlier.\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-none-merged.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-421\|BOXP-421: none plus merged\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-421.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-421.md" 'Already-merged PR\(s\) skipped gates and codex review: https://github.com/boxp/example/pull/123, https://github.com/boxp/example/pull/456\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-421.md" 'Review gate failed'
  summary="$(find "${state}/runs/BOXP-421" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':merged-pr-urls \["https://github.com/boxp/example/pull/123" "https://github.com/boxp/example/pull/456"\]'
}

test_review_with_open_and_merged_prs_gates_open_only() {
  local tmp vault state bin prompt_log summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompts.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-422|BOXP-422: open and merged]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-422 in-progress codex boxp/example

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_TIMEOUT_SECONDS=30 CODEX_TASK_BOARD_PR_GATE_POLL_SECONDS=1 CODEX_FAKE_PROMPT_LOG="${prompt_log}" GH_FAKE_PR_STATE_123=MERGED CODEX_FAKE_MESSAGE=$'Context: https://github.com/boxp/example/pull/123 (merged)\nCreated PR: https://github.com/boxp/example/pull/456\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-open-and-merged.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-422\|BOXP-422: open and merged\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-422.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-422.md" 'Already-merged PR\(s\) skipped gates and codex review: https://github.com/boxp/example/pull/123\.'
  summary="$(find "${state}/runs/BOXP-422" -name summary.edn -print | sort | tail -n 1)"
  assert_file_contains "${summary}" ':checked-pr-urls \["https://github.com/boxp/example/pull/456"\]'
  assert_file_contains "${summary}" ':merged-pr-urls \["https://github.com/boxp/example/pull/123"\]'
  assert_file_contains "${prompt_log}" '^PR: https://github.com/boxp/example/pull/456$'
  assert_file_not_contains "${prompt_log}" '^PR: https://github.com/boxp/example/pull/123$'
}

test_retryable_pr_gate_failure_does_not_persist_raw_reason_in_notes() {
  local tmp vault state bin diagnostic
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-454|BOXP-454: retry note redaction]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-454 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"unit-token=super-secret-token","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-retry-note-redaction.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-454\|BOXP-454: retry note redaction\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-454.md" 'PR gate failed; inspect the referenced run artifacts\.'
  assert_file_contains "${vault}/Tickets/BOXP-454.md" 'category=ci-check-failure; detail=One or more required CI checks failed\.'
  assert_file_not_contains "${vault}/Tickets/BOXP-454.md" 'super-secret-token'
  assert_file_not_contains "${vault}/Tickets/BOXP-454.md" 'unit-token='
  assert_run_summary_contains "${state}" BOXP-454 ':diagnostic \{:path ".*/pr-gate-diagnostic\.edn", :category "ci-check-failure"'
  diagnostic="$(find "${state}/runs/BOXP-454" -name pr-gate-diagnostic.edn -print | head -n 1)"
  [[ -n "${diagnostic}" ]] || fail "expected a safe PR gate diagnostic artifact"
  assert_file_contains "${diagnostic}" ':category "ci-check-failure"'
  assert_file_not_contains "${diagnostic}" 'super-secret-token'
  assert_file_not_contains "${diagnostic}" 'unit-token='
}

test_review_gate_retry_limit_blocks() {
  local tmp vault state bin i
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-414|BOXP-414: retry limit]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-414 in-progress codex boxp/example

  for i in 1 2 3; do
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=2 GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-retry-limit-"${i}".out
  done

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-414\|BOXP-414: retry limit\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-414.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-414.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-414.md" 'Review gate failed \(ci\)'
  assert_file_contains "${vault}/Tickets/BOXP-414.md" 'category=pr-gate-retry-limit'
  assert_file_contains "${vault}/Tickets/BOXP-414.md" 'inspect run artifacts:'
  assert_run_summary_contains "${state}" BOXP-414 ':retry-exhausted\? true'
}

test_review_gate_retry_limit_is_scoped_to_failure_reason() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-453|BOXP-453: retry reason scope]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-453 in-progress codex boxp/example

  # Two identical failures consume their own budget. A distinct CI failure
  # must start at 1/2 instead of incorrectly blocking on the third run.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=2 GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-retry-reason-unit-1.out
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=2 GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-retry-reason-unit-2.out
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=2 GH_FAKE_CHECKS='[{"name":"integration","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-retry-reason-integration.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-453\|BOXP-453: retry reason scope\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-453.md" 'Retrying with Codex instruction 1/2'
  assert_file_not_contains "${vault}/Tickets/BOXP-453.md" 'category=pr-gate-retry-limit'
}

test_review_gate_pass_after_retry_moves_review() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-415|BOXP-415: pass after retry]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-415 in-progress codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-retry-then-pass-1.out
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-review-retry-then-pass-2.out

  assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-415\|BOXP-415: pass after retry\]\].*status::ready'
  assert_file_contains "${vault}/Tickets/BOXP-415.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-415.md" 'PR: https://github.com/boxp/example/pull/123'
  assert_file_contains "${vault}/Tickets/BOXP-415.md" 'Review gates passed'
  assert_file_not_contains "${state}/state.edn" 'BOXP-415'
}

test_groom_prompt_contains_investigation_steps() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}" "${vault}/Boards" "${vault}/Tickets"
  make_fake_codex "${bin}"
  cat >"${vault}/Boards/Task Board.md" <<'EOF'
# Task Board

## Backlog
- [ ] [[Tickets/BOXP-600|BOXP-600: groom prompt]] #ticket status::backlog

## Ready

## In Progress

## Blocked

## Review

## Done
EOF
  write_ticket "${vault}" BOXP-600 backlog codex

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-groom-prompt.out

  assert_file_contains "${prompt_log}" 'First investigate before writing'
  assert_file_contains "${prompt_log}" 'Notes'
  assert_file_contains "${prompt_log}" 'GitHub'
  assert_file_contains "${prompt_log}" 'gh CLI'
  assert_file_contains "${prompt_log}" 'Fill Context with investigation findings'
  assert_file_contains "${prompt_log}" 'Fill Plan with concrete implementation steps'
}

test_implement_prompt_includes_append_note() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-603|BOXP-603: append-note]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-603 in-progress codex

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-append-note-codex.out

  assert_file_contains "${prompt_log}" 'append-note BOXP-603'
  assert_file_contains "${prompt_log}" 'milestone'
}

test_fable_implement_prompt_includes_append_note() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/claude-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-604|BOXP-604: fable append-note]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-604 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
    CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-append-note-fable.out

  assert_file_contains "${prompt_log}" 'append-note BOXP-604'
  assert_file_contains "${prompt_log}" 'milestone'
  assert_file_contains "${prompt_log}" '\.claude/skills/obsidian-task-board'
}

test_ai_ops_alerts_prompt_section_and_summary() {
  # BOXP-405: the runner reads AiOps* alerts once per run and shows the agent
  # only allowlisted names; summary.edn keeps the names and the read status.
  local tmp vault state bin prompt_log response arg_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/claude-prompt.log"
  response="${tmp}/alerts.json"
  arg_log="${tmp}/curl-args.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_claude "${bin}"
  make_fake_curl "${bin}"
  cat >"${response}" <<'EOF'
{"status":"success","data":{"alerts":[
 {"labels":{"alertname":"Watchdog","severity":"none"},"annotations":{"description":"pipeline"},"state":"firing","activeAt":"2026-11-04T00:00:00Z","value":"1e+00"},
 {"labels":{"alertname":"AiOpsOutcomeMeasurementStale","severity":"warning","component":"ai-ops","definition_version":"outcome/v1-draft"},"annotations":{"description":"SECRET-ANNOTATION"},"state":"pending","activeAt":"2026-11-04T00:00:00Z","value":"0e+00"},
 {"labels":{"alertname":"AiOpsOutcomeBurnFast","severity":"warning","component":"ai-ops","window":"7d","definition_version":"outcome/v1-draft"},"annotations":{"description":"SECRET-ANNOTATION"},"state":"firing","activeAt":"2026-11-04T00:00:00Z","value":"2.5e+00"}
]}}
EOF
  write_board "${vault}" "- [ ] [[Tickets/BOXP-640|BOXP-640: ai ops alerts]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-640 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
    CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID=ds-test \
    GRAFANA_URL='http://grafana.test:3000/' \
    GRAFANA_SERVICE_ACCOUNT_TOKEN='glsa_fake_token_value' \
    CURL_FAKE_RESPONSE_FILE="${response}" \
    CURL_FAKE_ARG_LOG="${arg_log}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-alerts.out

  assert_file_contains "${prompt_log}" '^AI Ops decision support'
  assert_file_contains "${prompt_log}" 'Status: alerts AiOpsOutcomeBurnFast\{state=firing,severity=warning,window=7d,definition_version=outcome/v1-draft\}; AiOpsOutcomeMeasurementStale\{state=pending,severity=warning,definition_version=outcome/v1-draft\}\.'
  assert_file_contains "${prompt_log}" 'Not allowed because of these alerts'
  assert_file_not_contains "${prompt_log}" 'Watchdog'
  assert_file_not_contains "${prompt_log}" 'SECRET-ANNOTATION'
  assert_file_not_contains "${prompt_log}" 'glsa_fake_token_value'
  assert_file_contains "${arg_log}" '--max-time 5 .*http://grafana.test:3000/api/datasources/proxy/uid/ds-test/api/v1/alerts'
  assert_file_not_contains "${arg_log}" 'glsa_fake_token_value'
  assert_run_summary_contains "${state}" BOXP-640 ':ai-ops-alerts-status "ok"'
  assert_run_summary_contains "${state}" BOXP-640 ':ai-ops-alerts \["AiOpsOutcomeBurnFast" "AiOpsOutcomeMeasurementStale"\]'
  assert_run_summary_contains "${state}" BOXP-640 ':result "done"'
  if grep -q 'SECRET-ANNOTATION' "$(find "${state}/runs/BOXP-640" -name summary.edn | sort | tail -n 1)"; then
    fail "summary must not keep alert annotations"
  fi
}

test_ai_ops_alerts_read_failure_is_unknown_not_empty() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/claude-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_claude "${bin}"
  make_fake_curl "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-641|BOXP-641: ai ops alerts down]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-641 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
    CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID=ds-test \
    GRAFANA_URL='http://grafana.test:3000' \
    GRAFANA_SERVICE_ACCOUNT_TOKEN='glsa_fake_token_value' \
    CURL_FAKE_EXIT=7 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-alerts-down.out

  assert_file_contains "${prompt_log}" "Status: unavailable \(measurement could not be read: curl-exit-7\)\. Treat this as unknown, not as 'no alerts'\."
  assert_run_summary_contains "${state}" BOXP-641 ':ai-ops-alerts-status "unavailable"'
  assert_run_summary_contains "${state}" BOXP-641 ':result "done"'
  if grep -q ':ai-ops-alerts \[' "$(find "${state}/runs/BOXP-641" -name summary.edn | sort | tail -n 1)"; then
    fail "an unavailable read must not record an empty alert list"
  fi
}

test_ai_ops_alerts_section_absent_when_disabled() {
  local tmp vault state bin prompt_log response
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  response="${tmp}/alerts.json"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_curl "${bin}"
  printf '%s\n' '{"status":"success","data":{"alerts":[]}}' >"${response}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-642|BOXP-642: ai ops alerts off]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-642 in-progress codex

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID='' \
    GRAFANA_URL='http://grafana.test:3000' \
    GRAFANA_SERVICE_ACCOUNT_TOKEN='glsa_fake_token_value' \
    CURL_FAKE_RESPONSE_FILE="${response}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-alerts-off.out

  assert_file_not_contains "${prompt_log}" 'AI Ops decision support'
  if grep -q ':ai-ops-alerts' "$(find "${state}/runs/BOXP-642" -name summary.edn | sort | tail -n 1)"; then
    fail "summary must not mention AI Ops alerts when the read is disabled"
  fi

  # Enabled with no AiOps alert firing: the section says so explicitly and
  # the summary records an empty list, distinct from an unavailable read.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-643|BOXP-643: ai ops alerts none]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-643 in-progress codex
  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID=ds-test \
    GRAFANA_URL='http://grafana.test:3000' \
    GRAFANA_SERVICE_ACCOUNT_TOKEN='glsa_fake_token_value' \
    CURL_FAKE_RESPONSE_FILE="${response}" \
    run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-alerts-none.out

  assert_file_contains "${prompt_log}" 'Status: no AiOps alerts are firing or pending\.'
  assert_run_summary_contains "${state}" BOXP-643 ':ai-ops-alerts-status "ok"'
  assert_run_summary_contains "${state}" BOXP-643 ':ai-ops-alerts \[\]'
}

test_groom_prompt_includes_append_note() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-605|BOXP-605: groom append-note]] #ticket status::backlog"
  write_ticket "${vault}" BOXP-605 backlog codex

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >/tmp/task-board-groom-append-note.out

  assert_file_contains "${prompt_log}" 'append-note BOXP-605'
  assert_file_contains "${prompt_log}" 'milestone'
}

# BOXP-987: every worker prompt names the existing observation routes (Grafana
# for Pod logs and metrics, Langfuse for agent run traces), says they are not
# mandatory, forbids new SA/RBAC for log reading and asks to record gaps.
test_observation_routes_prompt_section() {
  local tmp vault state bin prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/codex-prompt.log"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-987|BOXP-987: observation routes]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-987 in-progress codex

  PATH="${bin}:$PATH" \
    CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/observation-routes.out"

  assert_file_contains "${prompt_log}" '^Observation routes \(観測経路\):'
  assert_file_contains "${prompt_log}" 'not required for every task'
  assert_file_contains "${prompt_log}" 'Pod logs .*Grafana.*Loki'
  assert_file_contains "${prompt_log}" 'metrics.*Prometheus'
  assert_file_contains "${prompt_log}" '--expand-header'
  assert_file_contains "${prompt_log}" 'Langfuse.*session id is the ticket ID'
  assert_file_contains "${prompt_log}" 'Do not create or bind ServiceAccounts'
  assert_file_contains "${prompt_log}" 'When a route is unavailable or empty'
  assert_file_not_contains "${prompt_log}" 'glsa_'
}

test_assignee_model_routing() {
  CODEX_TASK_BOARD_AUTONOMY_V2=false bb "${RUNNER}" test
  # I1 deliberately has no activation switch, even with a requested opt-in.
  CODEX_TASK_BOARD_AUTONOMY_V2=true bb "${RUNNER}" test >/dev/null
}

test_assignee_model_tick_routing() {
  local tmp vault state bin args_log assignee expected_model
  local pairs=("codex:gpt-6.1-terra" "codex-sol:gpt-6.2-sol" "codex-full:gpt-6.2-sol" "codex-terra:gpt-6.1-terra" "codex-mini:gpt-5.6-luna" "codex-astra:gpt-6.3-astra")
  for pair in "${pairs[@]}"; do
    assignee="${pair%%:*}"
    expected_model="${pair##*:}"
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    args_log="${tmp}/codex-args.log"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    make_fake_gh "${bin}"
    write_board "${vault}" "- [ ] [[Tickets/BOXP-500|BOXP-500: model tick]] #ticket status::in-progress"
    write_ticket "${vault}" BOXP-500 in-progress "${assignee}"
    PATH="${bin}:$PATH" CODEX_FAKE_ARG_LOG="${args_log}" run_tick "${vault}" "${state}" env >"/tmp/task-board-model-tick-${assignee}.out"
    assert_file_contains "${args_log}" "exec.*--model ${expected_model}"
    assert_file_not_contains "${args_log}" 'model_reasoning_effort='
  done
}

test_assignee_reasoning_tick_routing() {
  local tmp vault state bin args_log assignee expected_model level
  local pairs=(
    "codex-minimal:gpt-6.1-terra:minimal"
    "codex-sol-low:gpt-6.2-sol:low"
    "codex-full-medium:gpt-6.2-sol:medium"
    "codex-sol-xhigh:gpt-6.2-sol:xhigh"
    "codex-terra-high:gpt-6.1-terra:high"
    "codex-mini-xhigh:gpt-5.6-luna:xhigh"
    "codex-astra-low:gpt-6.3-astra:low"
    "codex-astra-medium:gpt-6.3-astra:medium"
    "codex-astra-high:gpt-6.3-astra:high"
  )
  for pair in "${pairs[@]}"; do
    IFS=: read -r assignee expected_model level <<<"${pair}"
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    args_log="${tmp}/codex-args.log"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    write_board "${vault}" "- [ ] [[Tickets/BOXP-501|BOXP-501: reasoning tick]] #ticket status::in-progress"
    write_ticket "${vault}" BOXP-501 in-progress "${assignee}"
    PATH="${bin}:$PATH" CODEX_FAKE_ARG_LOG="${args_log}" run_tick "${vault}" "${state}" env >"/tmp/task-board-reasoning-tick-${assignee}.out"
    assert_file_contains "${args_log}" "exec.*--model ${expected_model}.*-c model_reasoning_effort=${level}"
    assert_file_contains "${vault}/Tickets/BOXP-501.md" '^status: done$'
  done
}

test_invalid_reasoning_assignees_are_ignored() {
  local tmp vault state bin args_log assignee
  local assignees=("codex-terra-ultra" "unknown-high" "fable-high" "codex-astra-minimal" "codex-astra-xhigh" "codex-sol-minimal" "codex-full-minimal")
  for assignee in "${assignees[@]}"; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    args_log="${tmp}/codex-args.log"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    write_board "${vault}" "- [ ] [[Tickets/BOXP-502|BOXP-502: invalid reasoning]] #ticket status::in-progress"
    write_ticket "${vault}" BOXP-502 in-progress "${assignee}"
    PATH="${bin}:$PATH" CODEX_FAKE_ARG_LOG="${args_log}" run_tick "${vault}" "${state}" env >"/tmp/task-board-invalid-reasoning-${assignee}.out"
    [[ ! -e "${args_log}" ]] || fail "expected codex not to start for invalid assignee ${assignee}"
    [[ ! -d "${state}/runs/BOXP-502" ]] || fail "expected no run directory for invalid assignee ${assignee}"
  done
}

test_codex_astra_assignee_includes_delegation_policy() {
  local tmp vault state bin prompt_log args_log summary last_message assignee
  for assignee in "codex-astra" "codex-astra-low" "codex-astra-medium" "codex-astra-high"; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    prompt_log="${tmp}/codex-prompt.log"
    args_log="${tmp}/codex-args.log"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    make_fake_gh "${bin}"
    write_board "${vault}" "- [ ] [[Tickets/BOXP-160|BOXP-160: codex-astra]] #ticket status::in-progress"
    write_ticket "${vault}" BOXP-160 in-progress "${assignee}"

    PATH="${bin}:$PATH" \
      CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
      CODEX_FAKE_ARG_LOG="${args_log}" \
      CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
      run_tick "${vault}" "${state}" env >"/tmp/task-board-codex-astra-${assignee}.out"

    assert_file_contains "${prompt_log}" "^Task Board assignee/agent: ${assignee}$"
    assert_file_contains "${prompt_log}" 'Highest-capability model routing policy'
    assert_file_contains "${prompt_log}" 'You are the '"${assignee}"' top-tier entry point'
    assert_file_contains "${prompt_log}" 'gpt-6.3-astra'
    assert_file_contains "${prompt_log}" 'Aggressively delegate to lower-cost models'
    assert_file_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
    assert_file_contains "${prompt_log}" 'Do not fall back to another API key'
    assert_file_contains "${args_log}" "exec.*--model gpt-6.3-astra"
    assert_file_contains "${vault}/Boards/Task Board.md" '\[\[Tickets/BOXP-160\|BOXP-160: codex-astra\]\].*status::done'
    assert_file_contains "${vault}/Tickets/BOXP-160.md" '^status: done$'
    summary="$(find "${state}/runs/BOXP-160" -name summary.edn -print | sort | tail -n 1)"
    last_message="$(find "${state}/runs/BOXP-160" -name last-message.md -print | sort | tail -n 1)"
    assert_file_contains "${summary}" ':agent "'"${assignee}"'"'
    assert_file_contains "${last_message}" '^TASK_BOARD_RESULT: done$'
    if [[ "${assignee}" == codex-astra-* ]]; then
      assert_file_contains "${args_log}" "-c model_reasoning_effort=${assignee##*-}"
    fi
    rm -rf "${tmp}"
  done
}

test_concurrent_append_note_no_lost_writes() {
  local tmp vault ticket_file
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  mkdir -p "${vault}/Tickets"
  cat >"${vault}/Tickets/BOXP-999.md" <<'EOF'
---
id: BOXP-999
type: task
status: in-progress
priority: medium
assignee: codex
repo:
closed:
---

# BOXP-999: concurrent append test

## Notes
EOF
  local n=5
  local pids=()
  for i in $(seq 1 "${n}"); do
    bb "${HELPER}" append-note BOXP-999 --vault "${vault}" --source "test" --note "concurrent-note-${i}" &
    pids+=("$!")
  done
  for pid in "${pids[@]}"; do
    wait "${pid}"
  done
  ticket_file="${vault}/Tickets/BOXP-999.md"
  for i in $(seq 1 "${n}"); do
    grep -q "concurrent-note-${i}" "${ticket_file}" ||
      fail "note ${i} was lost in concurrent append-note writes"
  done
}

test_cross_vault_lock_isolation() {
  local tmp vault_a vault_b lock_dir lock_count
  tmp="$(mktemp -d)"
  vault_a="${tmp}/vault-a"
  vault_b="${tmp}/vault-b"
  lock_dir="/tmp/task-board-locks"
  mkdir -p "${vault_a}/Tickets" "${vault_b}/Tickets"
  rm -f "${lock_dir}"/BOXP-888* 2>/dev/null || true

  for vault in "${vault_a}" "${vault_b}"; do
    cat >"${vault}/Tickets/BOXP-888.md" <<'EOF'
---
id: BOXP-888
type: task
status: in-progress
priority: medium
assignee: codex
repo:
closed:
---

# BOXP-888: cross-vault test

## Notes
EOF
  done

  bb "${HELPER}" append-note BOXP-888 --vault "${vault_a}" --source "test" --note "vault-a-note"
  bb "${HELPER}" append-note BOXP-888 --vault "${vault_b}" --source "test" --note "vault-b-note"

  grep -q "vault-a-note" "${vault_a}/Tickets/BOXP-888.md" ||
    fail "vault-a note was not written"
  grep -q "vault-b-note" "${vault_b}/Tickets/BOXP-888.md" ||
    fail "vault-b note was not written"

  # With path-hash prefixing each vault must produce a distinct lock file.
  # Without path hashing both vaults would share one lock file (count == 1).
  lock_count="$(find "${lock_dir}" -mindepth 1 -maxdepth 1 -name '*BOXP-888*' 2>/dev/null | wc -l || true)"
  [ "${lock_count}" -ge 2 ] ||
    fail "expected >= 2 distinct lock files for cross-vault tickets (got ${lock_count}): separate vaults must not share a lock"
}

test_concurrent_board_update_no_lost_writes() {
  local tmp vault rounds failures i pid1 pid2 board_content found_1 found_2
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  mkdir -p "${vault}/Tickets" "${vault}/Boards"

  for id in BOXP-701 BOXP-702; do
    title="ticket-${id}"
    cat >"${vault}/Tickets/${id}.md" <<EOF
---
id: ${id}
type: task
status: backlog
priority: medium
assignee: boxp
reporter: boxp
project: BOXP
epic:
sprint:
repo:
estimate:
created: 2026-01-01
due:
closed:
tags:
  - ticket
---

# ${id}: ${title}

## Notes

initial note.
EOF
  done

  rounds=10
  failures=0
  for i in $(seq 1 "${rounds}"); do
    # Reset board to initial state with both tickets in Backlog
    cat >"${vault}/Boards/Task Board.md" <<'BOARD'
# Task Board

## Backlog

- [ ] [[Tickets/BOXP-701|BOXP-701: ticket-BOXP-701]] #ticket status::backlog priority::medium
- [ ] [[Tickets/BOXP-702|BOXP-702: ticket-BOXP-702]] #ticket status::backlog priority::medium

## Ready

## In Progress

## Review

## Blocked

## Done
BOARD
    # Reset tickets to backlog
    sed -i 's/^status: .*/status: backlog/' \
      "${vault}/Tickets/BOXP-701.md" "${vault}/Tickets/BOXP-702.md"

    # Run concurrent updates to different tickets
    bb "${HELPER}" update BOXP-701 --vault "${vault}" --lane "In Progress" >/dev/null 2>&1 &
    pid1=$!
    bb "${HELPER}" update BOXP-702 --vault "${vault}" --lane "In Progress" >/dev/null 2>&1 &
    pid2=$!
    wait "${pid1}" || true
    wait "${pid2}" || true

    board_content="$(cat "${vault}/Boards/Task Board.md")"
    found_1=0
    found_2=0
    grep -q "BOXP-701.*status::in-progress" < <(echo "${board_content}") && found_1=1 || true
    grep -q "BOXP-702.*status::in-progress" < <(echo "${board_content}") && found_2=1 || true

    if [ "${found_1}" -eq 0 ] || [ "${found_2}" -eq 0 ]; then
      failures=$((failures + 1))
    fi
  done

  [ "${failures}" -eq 0 ] ||
    fail "concurrent board updates lost entries in ${failures}/${rounds} rounds"
}

test_task_board_pbt_properties() { bb "${ROOT_DIR}/tests/codex-workspace/task_board_pbt_test.bb"; }

# BOXP-1200: the progress / stagnation continuation policy (vault spec
# Projects/task-board-continuation-policy/spec.md, examples P1 and N1).
test_continuation_policy_unit() { bb "${ROOT_DIR}/tests/codex-workspace/task-board-continuation-policy-test.bb"; }
# Replay of the Lean model sequences (continuation-model/) until the model is in
# test-task-board-lock-model.yml (a CI definition change, owner-confirmed).
test_continuation_model_replay() { bb "${ROOT_DIR}/tests/codex-workspace/task-board-continuation-trace-test.bb"; }

# BOXP-1370: tickets without a card (vault spec Projects/task-board-card-recovery/spec.md),
# with and without the vault writer lock. Listed here, not in the workflow: that
# would be a CI definition change (owner-confirmed).
test_card_recovery() {
  local lock_dir
  lock_dir="$(mktemp -d)"
  (
    cd "${ROOT_DIR}"
    env -u TASK_BOARD_VAULT_WRITER_LOCK_DIR bb tests/codex-workspace/task-board-card-recovery-test.bb
    TASK_BOARD_VAULT_WRITER_LOCK_DIR="${lock_dir}" bb tests/codex-workspace/task-board-card-recovery-test.bb
  )
  rm -rf "${lock_dir}"
}

# BOXP-1434: an unreadable ticket never ends the runner (vault spec
# Projects/task-board-unreadable-ticket/spec.md), with and without the vault writer lock.
test_unreadable_ticket() {
  local lock_dir
  lock_dir="$(mktemp -d)"
  (
    cd "${ROOT_DIR}"
    env -u TASK_BOARD_VAULT_WRITER_LOCK_DIR bb tests/codex-workspace/task-board-unreadable-ticket-test.bb
    TASK_BOARD_VAULT_WRITER_LOCK_DIR="${lock_dir}" bb tests/codex-workspace/task-board-unreadable-ticket-test.bb
  )
  rm -rf "${lock_dir}"
}

# BOXP-1439: starts held back by the disk guard, the finite early prunes and the incident
# response ticket as relief (vault spec Projects/lolice-incident-recovery/spec.md 13).
test_start_guard() { (cd "${ROOT_DIR}" && bb tests/codex-workspace/task-board-start-guard-test.bb); }

# BOXP-1547: codex-workspace updates go in at a break between runs, interrupted tickets
# start first after a restart (vault spec Projects/codex-workspace-restart/spec.md R8-R17),
# and the replay of the Lean model sequences (rollout-gate-model/). Listed here, not in
# test-task-board-lock-model.yml: that would be a CI definition change (owner-confirmed).
test_rollout_gate() { (cd "${ROOT_DIR}" && bb tests/codex-workspace/task-board-rollout-gate-test.bb); }
test_rollout_gate_model_replay() { bb "${ROOT_DIR}/tests/codex-workspace/task-board-rollout-gate-trace-test.bb"; }

# U4 / U6 / U7 with the real runner process and a fake agent: BOXP-981 is emptied
# before the tick, BOXP-982 during its run (which returns done), BOXP-983 stays fine.
test_unreadable_ticket_end_to_end() {
  local tmp vault state bin pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-981|BOXP-981: test]] #ticket status::in-progress assignee::codex
- [ ] [[Tickets/BOXP-982|BOXP-982: test]] #ticket status::in-progress assignee::codex
- [ ] [[Tickets/BOXP-983|BOXP-983: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-981 in-progress codex
  write_ticket "${vault}" BOXP-982 in-progress codex
  write_ticket "${vault}" BOXP-983 in-progress codex
  cp "${vault}/Tickets/BOXP-981.md" "${tmp}/981"
  cp "${vault}/Tickets/BOXP-982.md" "${tmp}/982"
  : >"${vault}/Tickets/BOXP-981.md"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick" 2>&1 &
  pid=$!
  for _ in $(seq 1 150); do
    [[ "$(grep -c 'BOXP-98[23]' "${tmp}/starts" 2>/dev/null)" -ge 2 ]] && break
    sleep 0.1
  done
  : >"${vault}/Tickets/BOXP-982.md"
  wait "${pid}" || fail "the runner ended on an unreadable ticket: $(tail -5 "${tmp}/tick")"
  assert_file_not_contains "${tmp}/starts" BOXP-981
  assert_file_contains "${vault}/Tickets/BOXP-983.md" '^status: done$'
  [[ ! -s "${vault}/Tickets/BOXP-981.md" && ! -s "${vault}/Tickets/BOXP-982.md" ]] || fail 'an unreadable ticket was written'
  assert_run_summary_contains "${state}" BOXP-982 ':status :transition-pending'
  # Restored: BOXP-981 runs for the first time; the finished BOXP-982 is not run again.
  cp "${tmp}/981" "${vault}/Tickets/BOXP-981.md"
  cp "${tmp}/982" "${vault}/Tickets/BOXP-982.md"
  rm -f "${tmp}/starts"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1 || fail 'the tick after the restore failed'
  assert_file_contains "${tmp}/starts" BOXP-981
  assert_file_not_contains "${tmp}/starts" BOXP-982
  assert_file_contains "${vault}/Tickets/BOXP-981.md" '^status: done$'
  assert_file_contains "${vault}/Tickets/BOXP-982.md" '結果返却済みの保留'
}

test_continuation_progress_policy_end_to_end() {
  local tmp vault state bin prompt_log round
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/prompt"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"

  # P1: progress runs continue past the old limit (set to 2 here); no Owner stop.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-601|BOXP-601: progress]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-601 in-progress codex
  for round in 1 2 3 4 5 6 7 8 9 10; do
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_POLICY=progress CODEX_TASK_BOARD_CONTINUATION_LIMIT=2 \
      CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
      CODEX_FAKE_MESSAGE="TASK_BOARD_PROGRESS: 区分=進展; 段階=作成; 進展=改善 ${round}; 根拠=比較 ${round}; 次=続き
TASK_BOARD_REVIEW_PR: none
TASK_BOARD_RESULT: continue" run_tick "${vault}" "${state}" env >"${tmp}/p${round}"
    assert_file_contains "${vault}/Tickets/BOXP-601.md" '^status: ready$'
  done
  assert_file_contains "${vault}/Tickets/BOXP-601.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-601.md" '継続 通算 10・無進展 0・仮説検証 0・外の確認なし 10'
  assert_file_contains "${vault}/Tickets/BOXP-601.md" '節目の記録: 継続 通算 8'
  assert_file_not_contains "${vault}/Tickets/BOXP-601.md" '停滞関門'
  assert_file_contains "${prompt_log}" 'TASK_BOARD_PROGRESS: 区分=<進展|仮説検証|進展なし>'
  [[ ! -e "${state}/continuation-budget.edn" ]] || assert_file_not_contains "${state}/continuation-budget.edn" 'BOXP-601'

  # N1: the same failure again: the gate opens at the 3rd run, the 5th stops for the Owner.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-602|BOXP-602: stuck]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-602 in-progress codex
  for round in 1 2 3 4 5; do
    : >"${prompt_log}"
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_POLICY=progress \
      CODEX_FAKE_PROMPT_LOG="${prompt_log}" \
      CODEX_FAKE_MESSAGE=$'TASK_BOARD_PROGRESS: 区分=進展なし; 段階=検証; 進展=なし; 根拠=同じ失敗; 次=再試行\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
      run_tick "${vault}" "${state}" env >"${tmp}/n${round}"
    if [[ "${round}" == 3 ]]; then
      assert_file_contains "${vault}/Tickets/BOXP-602.md" '停滞関門: 理由=無進展 3 連続'
      assert_file_contains "${vault}/Tickets/BOXP-602.md" '^status: ready$'
    fi
    if [[ "${round}" == 4 ]]; then
      assert_file_contains "${prompt_log}" 'Stagnation gate .停滞関門. is open for this ticket'
      assert_file_contains "${vault}/Tickets/BOXP-602.md" '^status: ready$'
    fi
  done
  assert_file_contains "${vault}/Tickets/BOXP-602.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-602.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-602.md" 'category=stagnation-stop'
  # Stays stopped; the Owner's resume starts the counts again.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_POLICY=progress CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/n6"
  [[ ! -e "${tmp}/starts" ]] || fail 'a stagnation stop must not start again by itself'
  bb "${HELPER}" update BOXP-602 --vault "${vault}" --lane Blocked --assignee codex >/dev/null
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_POLICY=progress \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_PROGRESS: 区分=進展なし; 段階=検証; 進展=なし; 根拠=同じ失敗; 次=再試行\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/n7"
  assert_file_contains "${vault}/Tickets/BOXP-602.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-602.md" '継続 通算 1・無進展 1・'
}

prune_git() {
  git -c user.name=prune-test -c user.email=prune-test@example.com -c commit.gpgsign=false "$@"
}

make_prune_source_repo() {
  local source="$1"
  git init -q -b main "${source}"
  prune_git -C "${source}" commit -q --allow-empty -m init
  git -C "${source}" remote add origin https://github.com/boxp/example.git
  # Pretend the initial commit was fetched from GitHub.
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
}

write_prune_ticket() {
  local vault="$1"
  local ticket="$2"
  local status="$3"
  local closed="$4"
  write_ticket "${vault}" "${ticket}" "${status}" codex boxp/example
  sed -i "s/^closed:.*/closed: ${closed}/" "${vault}/Tickets/${ticket}.md"
}

# Adds a run worktree the same way prepare-repo-worktree! does and prints its path.
add_prune_run() {
  local state="$1"
  local source="$2"
  local ticket="$3"
  local run="$4"
  local checkout="${state}/workspaces/${ticket}/${run}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${checkout}")"
  git -C "${source}" worktree add -q -b "codex-task-board/${ticket}-${run}" "${checkout}" HEAD
  printf '%s\n' "${checkout}"
}

# Commits a file in a checkout and prints the new commit SHA.
prune_commit() {
  local checkout="$1"
  local name="$2"
  printf '%s\n' "${name}" >"${checkout}/${name}"
  git -C "${checkout}" add "${name}"
  prune_git -C "${checkout}" commit -q -m "${name}"
  git -C "${checkout}" rev-parse HEAD
}

run_prune() {
  local vault="$1"
  local state_root="$2"
  shift 2
  CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE="${CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE:-false}" \
    CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state_root}" \
    bb "${RUNNER}" prune-workspaces "$@"
}

test_stale_prune_studio_dist() {
  local tmp vault state bin source other known out ws ticket run co i dist
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  other="${tmp}/other"
  known="${tmp}/known"
  out="${tmp}/out"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" remote set-url origin https://github.com/boxp/arch.git
  mkdir -p "${source}/apps/kohako-studio/web/public"
  printf 'dist/\nresults/\n' >"${source}/.gitignore"
  printf 'abcd' >"${source}/apps/kohako-studio/web/public/copied.txt"
  touch "${source}/apps/kohako-studio/web/"{package.json,package-lock.json,vite.config.ts,candidates.html}
  git -C "${source}" add .
  prune_git -C "${source}" commit -q -m fixture
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
  git -C "${source}" rev-list HEAD >"${known}"
  git clone -q "${source}" "${other}"
  git -C "${other}" remote set-url origin https://github.com/boxp/example.git
  write_board "${vault}" ''
  for ticket in $(seq 920 933); do
    ticket="BOXP-${ticket}"
    write_prune_ticket "${vault}" "${ticket}" blocked 2020-01-01
    for i in 1 2 3 4; do
      run="2020010${i}T000000Z"
      if [[ "${ticket}" == BOXP-930 ]]; then co="$(add_prune_run "${state}" "${other}" "${ticket}" "${run}")"; else co="$(add_prune_run "${state}" "${source}" "${ticket}" "${run}")"; fi
      dist="${co}/apps/kohako-studio/web/dist"
      mkdir -p "${dist}/assets"
      printf html >"${dist}/index.html"
      printf entry >"${dist}/candidates.html"
      printf asset >"${dist}/assets/main-Abc_1234.js"
      cp "${co}/apps/kohako-studio/web/public/copied.txt" "${dist}/copied.txt"
      if [[ "${i}" == 1 ]]; then
        case "${ticket}" in
          BOXP-921) echo x >"${dist}/render.png" ;;
          BOXP-922) printf wxyz >"${dist}/copied.txt" ;;
          BOXP-923)
            echo x >"${co}/apps/kohako-studio/web/public/untracked.txt"
            echo x >"${dist}/untracked.txt"
            echo apps/kohako-studio/web/public/untracked.txt >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
            ;;
          BOXP-924) ln -s index.html "${dist}/link" ;;
          BOXP-925) ln "${dist}/index.html" "${dist}/studio.html" ;;
          BOXP-926)
            mkdir -p "${co}/apps/g2-client/dist"
            touch "${co}/apps/g2-client/dist/a"
            ;;
          BOXP-927)
            mkdir -p "${co}/x/apps/kohako-studio/web/dist"
            touch "${co}/x/apps/kohako-studio/web/dist/a"
            ;;
          BOXP-928) echo dirty >"${co}/dirty" ;;
          BOXP-931)
            mkdir -p "${co}/results"
            touch "${co}/results/a"
            ;;
          BOXP-933) printf html >"${dist}/extra.html" ;;
          BOXP-932)
            git -C "${co}" rm -q --cached apps/kohako-studio/web/vite.config.ts
            echo apps/kohako-studio/web/vite.config.ts >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
            ;;
        esac
      fi
    done
  done
  printf '{:ticket "BOXP-929" :run-id "20200101T000000Z"}\n' >"${state}/locks/BOXP-929.edn"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${ws}/BOXP-920/20200101T000000Z" && ! -e "${ws}/BOXP-920/20200102T000000Z" ]] || fail 'normal studio dist retained'
  [[ -d "${ws}/BOXP-920/20200103T000000Z" && -d "${ws}/BOXP-920/20200104T000000Z" ]] || fail 'latest studio dist removed'
  for i in $(seq 921 933); do [[ -d "${ws}/BOXP-${i}/20200101T000000Z" ]] || fail "unsafe studio run removed: ${i}"; done
  # A dist HTML page counts as a build entry only when its source is tracked.
  assert_file_contains "${out}" 'BOXP-933/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/extra.html'
  assert_file_contains "${out}" 'BOXP-921/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/render.png'
  assert_file_contains "${out}" 'BOXP-922/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/copied.txt'
  assert_file_contains "${out}" 'BOXP-923/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/public/untracked.txt'
  assert_file_contains "${out}" 'BOXP-924/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/link'
  assert_file_contains "${out}" 'BOXP-925/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/'
  assert_file_contains "${out}" 'BOXP-926/20200101T000000Z.*reason=ignored-unknown path=apps/g2-client/dist/'
  assert_file_contains "${out}" 'BOXP-927/20200101T000000Z.*reason=ignored-unknown path=x/apps/kohako-studio/web/dist/'
  assert_file_contains "${out}" 'BOXP-928/20200101T000000Z.*reason=uncommitted-changes'
  assert_file_contains "${out}" 'BOXP-930/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/web/dist/'
  assert_file_contains "${out}" 'BOXP-931/20200101T000000Z.*reason=ignored-unknown path=results/'
  co="${ws}/BOXP-923/20200101T000000Z/ghq/github.com/boxp/example"
  TEST_RUNNER="${RUNNER}" TEST_CHECKOUT="${co}" bb -e '(System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER")) (println (studio-dist-hold (System/getenv "TEST_CHECKOUT")))' >"${tmp}/public-hold"
  assert_file_contains "${tmp}/public-hold" 'ignored-unknown path=apps/kohako-studio/web/dist/untracked.txt'
  co="${ws}/BOXP-932/20200101T000000Z/ghq/github.com/boxp/example"
  TEST_RUNNER="${RUNNER}" TEST_CHECKOUT="${co}" bb -e '(System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER")) (println (studio-dist-hold (System/getenv "TEST_CHECKOUT")))' >"${tmp}/input-hold"
  assert_file_contains "${tmp}/input-hold" 'studio-dist-build-input-untracked path=apps/kohako-studio/web/vite.config.ts'
  unset CODEX_TASK_BOARD_PRUNE_PROC_ROOT CODEX_TASK_BOARD_PRUNE_MOUNTINFO
  rm -rf "${tmp}"
}

test_stale_prune_bff_dist() {
  local tmp vault state bin source other known out ws ticket run co i dist
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  other="${tmp}/other"
  known="${tmp}/known"
  out="${tmp}/out"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" remote set-url origin https://github.com/boxp/arch.git
  mkdir -p "${source}/apps/kohako-studio/bff/src/sub"
  printf 'dist/\n' >"${source}/.gitignore"
  printf '{"compilerOptions":{"target":"ES2022","module":"NodeNext","moduleResolution":"NodeNext","strict":true,"skipLibCheck":true,"outDir":"dist","rootDir":"src","types":["node"]},"include":["src/**/*.ts"],"exclude":["src/**/*.test.ts","src/**/*.fixture.ts"]}' >"${source}/apps/kohako-studio/bff/tsconfig.json"
  touch "${source}/apps/kohako-studio/bff/"{package.json,package-lock.json} "${source}/apps/kohako-studio/bff/src/"{app.ts,app.test.ts} "${source}/apps/kohako-studio/bff/src/sub/x.ts"
  git -C "${source}" add .
  prune_git -C "${source}" commit -q -m fixture
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
  git -C "${source}" rev-list HEAD >"${known}"
  git clone -q "${source}" "${other}"
  git -C "${other}" remote set-url origin https://github.com/boxp/example.git
  write_board "${vault}" ''
  for ticket in $(seq 940 954); do
    ticket="BOXP-${ticket}"
    write_prune_ticket "${vault}" "${ticket}" blocked 2020-01-01
    for i in 1 2 3 4; do
      run="2020010${i}T000000Z"
      if [[ "${ticket}" == BOXP-947 ]]; then co="$(add_prune_run "${state}" "${other}" "${ticket}" "${run}")"; else co="$(add_prune_run "${state}" "${source}" "${ticket}" "${run}")"; fi
      dist="${co}/apps/kohako-studio/bff/dist"
      mkdir -p "${dist}/sub"
      touch "${dist}/app.js" "${dist}/sub/x.js"
      if [[ "${i}" == 1 ]]; then
        case "${ticket}" in
          BOXP-941) touch "${dist}/extra.png" ;;
          BOXP-942) touch "${dist}/app.test.js" ;;
          BOXP-943) touch "${dist}/gone.js" ;;
          BOXP-944) ln -s app.js "${dist}/link.js" ;;
          BOXP-945) ln "${dist}/app.js" "${dist}/other.js" ;;
          BOXP-946)
            mkdir -p "${co}/x/apps/kohako-studio/bff/dist"
            touch "${co}/x/apps/kohako-studio/bff/dist/a"
            ;;
          BOXP-948) echo dirty >"${co}/dirty" ;;
          BOXP-949)
            git -C "${co}" rm -q --cached apps/kohako-studio/bff/tsconfig.json
            echo apps/kohako-studio/bff/tsconfig.json >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
            ;;
          BOXP-950)
            printf '{"compilerOptions":{"outDir":"dist","rootDir":"src","sourceMap":true}}' >"${co}/apps/kohako-studio/bff/tsconfig.json"
            git -C "${co}" add .
            prune_git -C "${co}" commit -q -m sourcemap
            git -C "${co}" rev-parse HEAD >>"${known}"
            ;;
          BOXP-952)
            touch "${co}/apps/kohako-studio/bff/src/decl.d.ts"
            git -C "${co}" add .
            prune_git -C "${co}" commit -q -m declaration
            git -C "${co}" rev-parse HEAD >>"${known}"
            touch "${dist}/decl.d.js"
            ;;
          BOXP-953)
            printf '{"compilerOptions":{"outDir":"dist","rootDir":"src","noEmit":true},"include":["src/**/*.ts"]}' >"${co}/apps/kohako-studio/bff/tsconfig.json"
            git -C "${co}" add .
            prune_git -C "${co}" commit -q -m noemit
            git -C "${co}" rev-parse HEAD >>"${known}"
            ;;
          BOXP-954)
            printf '{"compilerOptions":{"outDir":"dist","rootDir":"src"},"include":["src/sub/**/*.ts"]}' >"${co}/apps/kohako-studio/bff/tsconfig.json"
            git -C "${co}" add .
            prune_git -C "${co}" commit -q -m narrow-include
            git -C "${co}" rev-parse HEAD >>"${known}"
            ;;
        esac
      fi
    done
  done
  printf '{:ticket "BOXP-951" :run-id "20200101T000000Z"}\n' >"${state}/locks/BOXP-951.edn"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${ws}/BOXP-940/20200101T000000Z" && ! -e "${ws}/BOXP-940/20200102T000000Z" && -d "${ws}/BOXP-940/20200103T000000Z" && -d "${ws}/BOXP-940/20200104T000000Z" ]] || fail 'normal bff dist retention incorrect'
  for i in $(seq 941 954); do [[ -d "${ws}/BOXP-${i}/20200101T000000Z" ]] || fail "unsafe bff run removed: ${i}"; done
  for pair in '941 extra.png' '942 app.test.js' '943 gone.js' '944 link.js' '945 app.js' '952 decl.d.js'; do
    read -r i path <<<"${pair}"
    assert_file_contains "${out}" "BOXP-${i}/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/bff/dist/${path}"
  done
  assert_file_contains "${out}" 'BOXP-946/20200101T000000Z.*reason=ignored-unknown path=x/apps/kohako-studio/bff/dist/'
  assert_file_contains "${out}" 'BOXP-947/20200101T000000Z.*reason=ignored-unknown path=apps/kohako-studio/bff/dist/'
  assert_file_contains "${out}" 'BOXP-948/20200101T000000Z.*reason=uncommitted-changes'
  assert_file_contains "${out}" 'BOXP-950/20200101T000000Z.*reason=bff-dist-tsconfig-unsupported'
  assert_file_contains "${out}" 'BOXP-953/20200101T000000Z.*reason=bff-dist-tsconfig-unsupported'
  assert_file_contains "${out}" 'BOXP-954/20200101T000000Z.*reason=bff-dist-tsconfig-unsupported'
  co="${ws}/BOXP-949/20200101T000000Z/ghq/github.com/boxp/example"
  TEST_RUNNER="${RUNNER}" TEST_CHECKOUT="${co}" bb -e '(System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER")) (println (bff-dist-hold (System/getenv "TEST_CHECKOUT")))' >"${tmp}/input-hold"
  assert_file_contains "${tmp}/input-hold" 'bff-dist-build-input-untracked path=apps/kohako-studio/bff/tsconfig.json'
  unset CODEX_TASK_BOARD_PRUNE_PROC_ROOT CODEX_TASK_BOARD_PRUNE_MOUNTINFO
  rm -rf "${tmp}"
}

test_workspace_reuse_bff_dist() {
  local tmp ws old dist mode
  for mode in enabled disabled both; do
    tmp="$(mktemp -d)"
    reuse_fixture "$tmp"
    ws="$tmp/state/workspaces"
    git -C "$tmp/source" remote set-url origin https://github.com/boxp/arch.git
    mkdir -p "$tmp/source/apps/kohako-studio/bff/src"
    printf 'dist/\n' >"$tmp/source/.gitignore"
    printf '{"compilerOptions":{"outDir":"dist","rootDir":"src"},"include":["src/**/*.ts"]}' >"$tmp/source/apps/kohako-studio/bff/tsconfig.json"
    touch "$tmp/source/apps/kohako-studio/bff/"{package.json,package-lock.json} "$tmp/source/apps/kohako-studio/bff/src/app.ts"
    if [[ "$mode" == both ]]; then
      mkdir -p "$tmp/source/apps/kohako-studio/web/public"
      printf abcd >"$tmp/source/apps/kohako-studio/web/public/copied.txt"
      touch "$tmp/source/apps/kohako-studio/web/"{package.json,package-lock.json,vite.config.ts}
    fi
    git -C "$tmp/source" add .
    prune_git -C "$tmp/source" commit -q -m fixture
    git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
    git -C "$tmp/source" rev-list HEAD >"$tmp/known"
    old="$ws/BOXP-908/20200101T000000Z/ghq/github.com/boxp/arch"
    mkdir -p "$(dirname "$old")"
    git -C "$tmp/source" worktree add -q -b codex-task-board/BOXP-908-20200101T000000Z "$old" HEAD
    dist="$old/apps/kohako-studio/bff/dist"
    mkdir -p "$dist"
    touch "$dist/app.js"
    if [[ "$mode" == both ]]; then
      mkdir -p "$old/apps/kohako-studio/web/dist"
      printf abcd >"$old/apps/kohako-studio/web/dist/copied.txt"
    fi
    reuse_lock "$tmp" BOXP-908 20200102T000000Z
    reuse_prepare "$tmp" BOXP-908 20200102T000000Z boxp/arch >"$tmp/o"
    assert_file_contains "$tmp/o" ':reused-from "20200101T000000Z"'
    old="$ws/BOXP-908/20200102T000000Z/ghq/github.com/boxp/arch"
    [[ -f "$old/apps/kohako-studio/bff/dist/app.js" ]] || fail 'bff dist not carried over'
    # An edited source on the new base keeps the output regenerable: reuse.
    echo 'export {}' >"$tmp/source/apps/kohako-studio/bff/src/app.ts"
    prune_git -C "$tmp/source" commit -q -am edit-source
    git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
    git -C "$tmp/source" rev-list HEAD >"$tmp/known"
    reuse_lock "$tmp" BOXP-908 20200103T000000Z
    reuse_prepare "$tmp" BOXP-908 20200103T000000Z boxp/arch >"$tmp/o"
    assert_file_contains "$tmp/o" ':reused-from "20200102T000000Z"'
    old="$ws/BOXP-908/20200103T000000Z/ghq/github.com/boxp/arch"
    [[ -f "$old/apps/kohako-studio/bff/dist/app.js" ]] || fail 'bff dist not carried over after source edit'
    if [[ "$mode" == disabled ]]; then printf '{:reuse-drop-dist false}\n' >"$tmp/state/generated-reclaim.edn"; fi
    if [[ "$mode" == both ]]; then
      printf efgh >"$tmp/source/apps/kohako-studio/web/public/copied.txt"
      git -C "$tmp/source" add apps/kohako-studio/web/public/copied.txt
    fi
    git -C "$tmp/source" rm -q apps/kohako-studio/bff/src/app.ts
    prune_git -C "$tmp/source" commit -q -m remove-source
    git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
    git -C "$tmp/source" rev-list HEAD >"$tmp/known"
    reuse_lock "$tmp" BOXP-908 20200104T000000Z
    reuse_prepare "$tmp" BOXP-908 20200104T000000Z boxp/arch >"$tmp/o"
    if [[ "$mode" == disabled ]]; then
      assert_file_contains "$tmp/o" ':reuse-fallback "bff-dist-src-diff"'
      [[ -f "$old/apps/kohako-studio/bff/dist/app.js" ]] || fail 'disabled bff dist changed'
    else
      assert_file_contains "$tmp/o" ':reused-from "20200103T000000Z"'
      if [[ "$mode" == both ]]; then
        assert_file_contains "$tmp/o" ':reuse-base-reason "studio-dist-dropped"'
        [[ ! -e "$ws/BOXP-908/20200104T000000Z/ghq/github.com/boxp/arch/apps/kohako-studio/web/dist" ]] || fail 'studio dist not dropped'
      else
        assert_file_contains "$tmp/o" ':reuse-base-reason "bff-dist-dropped"'
      fi
      [[ ! -e "$old" && ! -e "$ws/BOXP-908/20200104T000000Z/ghq/github.com/boxp/arch/apps/kohako-studio/bff/dist" ]] || fail 'bff dist not dropped'
    fi
    rm -rf "$tmp"
  done
}

test_stale_prune() {
  local tmp vault state bin source known out ws ticket run co i
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known"
  out="${tmp}/out"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""
  for ticket in BOXP-901 BOXP-902 BOXP-903 BOXP-904 BOXP-905 BOXP-906 BOXP-907 BOXP-908 BOXP-909 BOXP-910; do
    if [[ "${ticket}" == BOXP-907 ]]; then
      write_prune_ticket "${vault}" "${ticket}" "done" "$(date -u +%Y-%m-%d)"
    else
      write_prune_ticket "${vault}" "${ticket}" blocked 2020-01-01
    fi
    for i in 1 2 3 4; do
      run="2020010${i}T000000Z"
      co="$(add_prune_run "${state}" "${source}" "${ticket}" "${run}")"
      if [[ "${i}" == 1 ]]; then
        case "${ticket}" in
          BOXP-910 | BOXP-902) echo dirty >"${co}/dirty" ;;
          BOXP-903) prune_commit "${co}" unpushed >/dev/null ;;
          BOXP-904)
            echo results/ >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
            mkdir -p "${co}/results"
            echo x >"${co}/results/out.bin"
            ;;
          BOXP-905)
            printf 'node_modules/\n.terraform/\n' >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
            mkdir -p "${co}/node_modules" "${co}/.terraform"
            touch "${co}/node_modules/x" "${co}/.terraform/x"
            ;;
          BOXP-908) echo note >"${ws}/${ticket}/${run}/agent-notes.md" ;;
        esac
      fi
    done
  done
  echo lock >"${state}/locks/BOXP-906.edn"
  printf '{:ticket "BOXP-909" :run-id "20200101T000000Z" :heartbeat-at "2020-01-01T00:00:00Z"}\n' >"${state}/locks/BOXP-909.edn"
  printf '{:ticket "BOXP-910" :run-id "20200105T000000Z"}\n' >"${state}/locks/BOXP-910.edn"
  # Scan a fixture process table: CI hosts have root processes whose cwd is
  # unreadable, which the fail-closed scan would (correctly) treat as a hold.
  mkdir -p "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo "22 1 0:21 / / rw - ext4 /dev/root rw" >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=false run_prune "${vault}" "${state}" >"${out}"
  for ticket in BOXP-909 BOXP-910; do
    for i in 1 2 3 4; do
      [[ -d "${ws}/${ticket}/2020010${i}T000000Z" ]] || fail "locked run removed with stale prune disabled: ${ticket}"
    done
  done
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" --dry-run >"${out}"
  [[ -d "${ws}/BOXP-901/20200101T000000Z" && -d "${ws}/BOXP-909/20200102T000000Z" && -d "${ws}/BOXP-910/20200102T000000Z" ]] || fail "stale dry run removed data"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  for ticket in BOXP-901 BOXP-905 BOXP-907; do
    [[ ! -e "${ws}/${ticket}/20200101T000000Z" && ! -e "${ws}/${ticket}/20200102T000000Z" ]] || fail "old stale runs retained: ${ticket}"
    [[ -d "${ws}/${ticket}/20200103T000000Z" && -d "${ws}/${ticket}/20200104T000000Z" ]] || fail "latest runs removed: ${ticket}"
  done
  for ticket in BOXP-902 BOXP-903 BOXP-904 BOXP-906 BOXP-908; do
    [[ -d "${ws}/${ticket}/20200101T000000Z" ]] || fail "unsafe stale run removed: ${ticket}"
  done
  for ticket in BOXP-909 BOXP-910; do
    [[ -d "${ws}/${ticket}/20200101T000000Z" && ! -e "${ws}/${ticket}/20200102T000000Z" && -d "${ws}/${ticket}/20200103T000000Z" && -d "${ws}/${ticket}/20200104T000000Z" ]] || fail "locked stale run retention incorrect: ${ticket}"
  done
  assert_file_contains "${out}" 'BOXP-910/20200101T000000Z.*reason=uncommitted-changes'
  assert_file_contains "${out}" 'reason=ignored-unknown path=results/'
  assert_file_contains "${out}" "reason=outside-checkout path=agent-notes.md"
  assert_file_contains "${out}" 'reason=uncommitted-changes'
  assert_file_contains "${out}" 'reason=commit-not-on-github'
  # A live process inside an otherwise deletable stale run keeps it.
  co="$(add_prune_run "${state}" "${source}" BOXP-901 20191231T000000Z)"
  mkdir -p "${tmp}/proc/101"
  ln -s "${co}" "${tmp}/proc/101/cwd"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  [[ -d "${ws}/BOXP-901/20191231T000000Z" ]] || fail "stale run with live process removed"
  assert_file_contains "${out}" "reason=process-active"
  # A locked ticket's old runs are inspected without the ticket guard, so the
  # live run's heartbeat is never stalled by GitHub lookups or deletion.
  write_prune_ticket "${vault}" BOXP-911 blocked 2020-01-01
  for i in 1 2 3 4; do
    co="$(add_prune_run "${state}" "${source}" BOXP-911 "2020010${i}T000000Z")"
    [[ "${i}" == 1 ]] && prune_commit "${co}" pushed >>"${known}"
  done
  printf '{:ticket "BOXP-911" :run-id "20200104T000000Z"}\n' >"${state}/locks/BOXP-911.edn"
  mkdir -p "${state}/lock-guards"
  touch "${state}/lock-guards/BOXP-911.lock"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" GH_FAKE_GUARD_PROBE_FILE="${state}/lock-guards/BOXP-911.lock" GH_FAKE_GUARD_PROBE_LOG="${tmp}/guard-probe" \
    CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${ws}/BOXP-911/20200101T000000Z" && -d "${ws}/BOXP-911/20200103T000000Z" && -d "${ws}/BOXP-911/20200104T000000Z" ]] || fail "locked ticket stale run retention incorrect"
  assert_file_contains "${tmp}/guard-probe" '^free$'
  if grep -q '^held$' "${tmp}/guard-probe"; then fail "ticket guard held during locked ticket inspection"; fi
  # A run that claims the ticket after the unguarded pre-check must not make
  # the guarded path inspect the remaining runs while holding the guard.
  write_prune_ticket "${vault}" BOXP-912 blocked 2020-01-01
  for i in 1 2 3 4; do
    co="$(add_prune_run "${state}" "${source}" BOXP-912 "2020010${i}T000000Z")"
    if [[ "${i}" -le 2 ]]; then
      prune_commit "${co}" pushed >"${tmp}/sha-912-${i}"
      cat "${tmp}/sha-912-${i}" >>"${known}"
    fi
  done
  mkdir -p "${state}/lock-guards"
  touch "${state}/lock-guards/BOXP-912.lock"
  : >"${tmp}/guard-probe-912"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" GH_FAKE_LOCK_ON_SHA="$(cat "${tmp}/sha-912-1")" GH_FAKE_LOCK_ON_LOOKUP="${state}/locks/BOXP-912.edn" GH_FAKE_LOCK_CONTENT='{:ticket "BOXP-912" :run-id "20200105T000000Z"}' \
    GH_FAKE_GUARD_PROBE_FILE="${state}/lock-guards/BOXP-912.lock" GH_FAKE_GUARD_PROBE_LOG="${tmp}/guard-probe-912" \
    CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${state}/locks/BOXP-912.edn" && -d "${ws}/BOXP-912/20200102T000000Z" ]] || fail "run inspected under guard after concurrent claim"
  if grep -q '^held$' "${tmp}/guard-probe-912"; then fail "ticket guard held after concurrent claim"; fi
  rm -f "${state}/locks/BOXP-912.edn"
  unset CODEX_TASK_BOARD_PRUNE_PROC_ROOT CODEX_TASK_BOARD_PRUNE_MOUNTINFO
}

test_prune_workspaces() {
  local tmp vault state bin source known out old recent today ws co ticket clone snapshot
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  recent="$(date -u +%Y%m%dT%H%M%SZ)-00000000-0000-0000-0000-000000000000"
  today="$(date -u +%Y-%m-%d)"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-301/${old}"
  : >"${known}"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >>"${known}"
  write_board "${vault}" ""

  # BOXP-301: old done, clean, commit is on GitHub -> run, branch and ticket dir are deleted.
  # A second checkout (independent clone outside ghq/) and a loose file go with the run.
  write_prune_ticket "${vault}" BOXP-301 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-301 "${old}")"
  prune_commit "${co}" pushed >>"${known}"
  git clone -q "${source}" "${ws}/BOXP-301/${old}/scratch/clone"
  git -C "${ws}/BOXP-301/${old}/scratch/clone" remote set-url origin git@github.com:boxp/example.git
  printf 'memo\n' >"${ws}/BOXP-301/${old}/notes.txt"
  printf '{:status :succeeded}\n' >"${state}/runs/BOXP-301/${old}/summary.edn"

  # BOXP-302: done but closed today -> kept.
  write_prune_ticket "${vault}" BOXP-302 "done" "${today}"
  add_prune_run "${state}" "${source}" BOXP-302 "${old}" >/dev/null

  # BOXP-303: review with a stale closed date -> kept.
  write_prune_ticket "${vault}" BOXP-303 review 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-303 "${old}" >/dev/null

  # BOXP-304: old done but locked -> kept. The lock is written after the tick
  # below, which would otherwise recover it as stale.
  write_prune_ticket "${vault}" BOXP-304 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-304 "${old}" >/dev/null

  # BOXP-305: old done with an untracked file -> held.
  write_prune_ticket "${vault}" BOXP-305 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-305 "${old}")"
  printf 'wip\n' >"${co}/untracked.txt"

  # BOXP-306: old done with a commit that is not on GitHub -> held.
  write_prune_ticket "${vault}" BOXP-306 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-306 "${old}")"
  prune_commit "${co}" unpushed >/dev/null

  # BOXP-307: old done, HEAD detached at a pushed commit while the run branch
  # points to a local-only commit the worktree never had checked out -> run
  # deleted, branch kept.
  write_prune_ticket "${vault}" BOXP-307 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-307 "${old}")"
  git -C "${co}" checkout -q --detach
  git -C "${source}" update-ref "refs/heads/codex-task-board/BOXP-307-${old}" \
    "$(prune_git -C "${source}" commit-tree -m local-only -p HEAD 'HEAD^{tree}')"

  # BOXP-308: empty directory without a ticket file -> deleted.
  mkdir -p "${ws}/BOXP-308"

  # BOXP-309: non-empty directory without a ticket file -> kept.
  add_prune_run "${state}" "${source}" BOXP-309 "${old}" >/dev/null

  # BOXP-310: old closed date but a recent run (reopened ticket) -> kept.
  write_prune_ticket "${vault}" BOXP-310 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-310 "${recent}" >/dev/null

  # BOXP-311: old done, origin is not GitHub -> held.
  write_prune_ticket "${vault}" BOXP-311 "done" 2020-01-01
  mkdir -p "${ws}/BOXP-311/${old}"
  git clone -q "${source}" "${ws}/BOXP-311/${old}/clone"

  # BOXP-312: old done, independent clone with a local-only branch other than HEAD -> held.
  write_prune_ticket "${vault}" BOXP-312 "done" 2020-01-01
  mkdir -p "${ws}/BOXP-312/${old}"
  clone="${ws}/BOXP-312/${old}/clone"
  git clone -q "${source}" "${clone}"
  git -C "${clone}" remote set-url origin https://github.com/boxp/example.git
  git -C "${clone}" checkout -q -b side
  prune_commit "${clone}" side-only >/dev/null
  git -C "${clone}" checkout -q main

  # BOXP-315: old done, independent clone with a local-only commit that only a tag points to -> held.
  write_prune_ticket "${vault}" BOXP-315 "done" 2020-01-01
  mkdir -p "${ws}/BOXP-315/${old}"
  clone="${ws}/BOXP-315/${old}/clone"
  git clone -q "${source}" "${clone}"
  git -C "${clone}" remote set-url origin https://github.com/boxp/example.git
  git -C "${clone}" checkout -q --detach
  prune_commit "${clone}" tag-only >/dev/null
  git -C "${clone}" tag local-release
  git -C "${clone}" checkout -q main

  # BOXP-314: old done, HEAD is covered by a stale remote-tracking ref but the
  # commit is gone from GitHub -> held. Tracking refs alone are not proof.
  write_prune_ticket "${vault}" BOXP-314 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-314 "${old}")"
  git -C "${source}" update-ref refs/remotes/origin/stale "$(prune_commit "${co}" force-pushed-away)"

  # A one-shot tick must not prune.
  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >"${tmp}/tick.out"
  [[ -d "${ws}/BOXP-301/${old}" ]] || fail "one-shot tick must not prune workspaces"
  assert_file_not_contains "${tmp}/tick.out" 'prune:'
  printf '{:ticket "BOXP-304"}\n' >"${state}/locks/BOXP-304.edn"

  # Dry run reports the plan and deletes nothing.
  snapshot="$(cd "${state}" && find workspaces locks runs | sort)"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" --dry-run >"${out}" ||
    fail "prune-workspaces --dry-run failed"
  [[ "$(cd "${state}" && find workspaces locks runs | sort)" == "${snapshot}" ]] ||
    fail "dry run must not change workspaces, locks or runs"
  git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-301-${old}" ||
    fail "dry run must not delete branches"
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-301/${old} \\(dry-run\\)$"
  assert_file_contains "${out}" "^prune: delete-empty ${ws}/BOXP-301 \\(dry-run\\)$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-305/${old} reason=uncommitted-changes checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-306/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" '^prune: summary deleted=2 stale-deleted=0 held=6 skipped=4 recent-runs=1 branches=1 empty-dirs=3 dry-run=true skipped-detail=locked:1,not-done:1,ticket-missing:1,within-retention:1( reclaimed-est-bytes=[0-9]+ held-bytes=[0-9]+)?$'

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" GH_FAKE_API_LOG="${tmp}/api.log" \
    run_prune "${vault}" "${state}" >"${out}" || fail "prune-workspaces failed"

  [[ ! -e "${ws}/BOXP-301" ]] || fail "expected old done clean run and its ticket directory to be deleted"
  if git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-301-${old}"; then
    fail "expected run branch with a pushed tip to be deleted"
  fi
  [[ -d "${ws}/BOXP-302/${old}" ]] || fail "expected done run inside retention to remain"
  [[ -d "${ws}/BOXP-303/${old}" ]] || fail "expected non-done run to remain"
  [[ -d "${ws}/BOXP-304/${old}" ]] || fail "expected locked ticket run to remain"
  [[ -f "${ws}/BOXP-305/${old}/ghq/github.com/boxp/example/untracked.txt" ]] ||
    fail "expected run with uncommitted changes to remain"
  [[ -d "${ws}/BOXP-306/${old}" ]] || fail "expected run with a commit missing on GitHub to remain"
  [[ ! -e "${ws}/BOXP-307" ]] || fail "expected run with pushed HEAD to be deleted"
  git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-307-${old}" ||
    fail "expected run branch with a local-only tip to remain"
  [[ ! -e "${ws}/BOXP-308" ]] || fail "expected empty ticket directory to be deleted"
  [[ -d "${ws}/BOXP-309/${old}" ]] || fail "expected run of a missing ticket to remain"
  [[ -d "${ws}/BOXP-310/${recent}" ]] || fail "expected recent run of an old done ticket to remain"
  [[ -d "${ws}/BOXP-311/${old}" ]] || fail "expected run with a non-GitHub origin to remain"
  [[ -d "${ws}/BOXP-312/${old}" ]] || fail "expected clone with a local-only branch to remain"
  [[ -d "${ws}/BOXP-315/${old}" ]] || fail "expected clone with a local-only tag to remain"
  [[ -d "${ws}/BOXP-314/${old}" ]] || fail "expected run whose HEAD is only on a stale tracking ref to remain"
  for ticket in BOXP-301 BOXP-307; do
    if grep -q "/workspaces/${ticket}/" < <(git -C "${source}" worktree list --porcelain); then
      fail "expected ${ticket} worktree to be unregistered from the source repository"
    fi
  done
  grep -q "/workspaces/BOXP-305/" < <(git -C "${source}" worktree list --porcelain) ||
    fail "expected held worktree to stay registered"
  [[ -f "${state}/runs/BOXP-301/${old}/summary.edn" ]] || fail "prune must not touch runs/"
  [[ -f "${state}/locks/BOXP-304.edn" ]] || fail "prune must not touch locks/"
  [[ ! -e "${state}/state.edn" ]] || fail "prune must not write state.edn"
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-301/${old}$"
  assert_file_contains "${out}" "^prune: delete-branch ${source}/.git codex-task-board/BOXP-301-${old}$"
  assert_file_contains "${out}" "^prune: keep-branch ${source}/.git codex-task-board/BOXP-307-${old} reason=tip-not-on-github "
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-311/${old} reason=origin-not-github checkout=clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-312/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-314/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" '^prune: summary deleted=2 stale-deleted=0 held=6 skipped=4 recent-runs=1 branches=1 empty-dirs=3 dry-run=false '
  # Each SHA is looked up at most once per pass.
  [[ -z "$(sort "${tmp}/api.log" | uniq -d)" ]] || fail "expected GitHub lookups to be cached per prune pass"

  # A second pass is idempotent and keeps reporting held runs.
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "second prune-workspaces failed"
  assert_file_contains "${out}" '^prune: summary deleted=0 stale-deleted=0 held=6 skipped=4 recent-runs=1 branches=0 empty-dirs=0 dry-run=false '

  # gh failures (auth, rate limit, network) are not treated as proof either way.
  write_prune_ticket "${vault}" BOXP-313 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-313 "${old}")"
  prune_commit "${co}" pushed-313 >>"${known}"
  cat >"${bin}/gh" <<'EOF'
#!/usr/bin/env bash
echo "gh: API rate limit exceeded (HTTP 403)" >&2
exit 1
EOF
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces with failing gh failed"
  [[ -d "${ws}/BOXP-313/${old}" ]] || fail "expected run to remain when gh cannot verify commits"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-313/${old} reason=github-check-failed sha=[0-9a-f]{40} checkout=ghq/github.com/boxp/example$"
}

# Adds `count` empty commits to a checkout. The message carries the checkout
# path: commit timestamps have second resolution, so two checkouts committing
# the same sequence on the same parent within one second would otherwise share
# commit SHAs and leak between fixtures (flaky on fast CI runners).
prune_empty_commits() {
  local checkout="$1"
  local count="$2"
  local i
  for ((i = 0; i < count; i++)); do
    prune_git -C "${checkout}" commit -q --allow-empty -m "empty ${i} ${checkout}"
  done
}

test_prune_holds_checkout_over_commit_limit() {
  local tmp vault state bin source known out old ws co
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  write_board "${vault}" ""

  # The commit the worktree was created at is in the HEAD reflog, so it counts
  # towards the limit together with the unpushed commits.
  # BOXP-331: exactly 200 commits to verify, all on GitHub -> deleted.
  write_prune_ticket "${vault}" BOXP-331 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-331 "${old}")"
  prune_empty_commits "${co}" 199
  git -C "${co}" log -g --format=%H HEAD | sort -u >"${known}"
  [[ "$(wc -l <"${known}")" -eq 200 ]] || fail "expected 200 commits to verify in the fixture"

  # BOXP-332: 201 commits to verify -> held without asking GitHub about any of them.
  write_prune_ticket "${vault}" BOXP-332 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-332 "${old}")"
  prune_empty_commits "${co}" 200
  git -C "${co}" rev-list HEAD --not --remotes >"${tmp}/over-limit-shas"
  cat "${tmp}/over-limit-shas" >>"${known}"

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" GH_FAKE_API_LOG="${tmp}/api.log" \
    run_prune "${vault}" "${state}" >"${out}" || fail "prune-workspaces at the commit limit failed"

  [[ ! -e "${ws}/BOXP-331" ]] || fail "expected run with exactly 200 commits to verify to be deleted"
  [[ -d "${ws}/BOXP-332/${old}" ]] || fail "expected run with 201 commits to verify to remain"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-332/${old} reason=too-many-unpushed-commits checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" '^prune: summary deleted=1 stale-deleted=0 held=1 '
  if grep -qxFf "${tmp}/over-limit-shas" "${tmp}/api.log"; then
    fail "expected no GitHub lookups for a checkout over the commit limit"
  fi
}

# BOXP-1093 spec 閉じ込め 7 (2026-12-07 codex review P0): a localllm-coder run
# publishes only what `git add -A` takes, so a done run of that route holding
# unknown ignored files (the model's diagnostics) is kept; other routes and
# regenerable outputs are deleted as before. 2026-12-07 codex review P0: in a
# localllm-coder run even a "regenerable" name (target/, node_modules/) keeps
# the run, since the model may keep its only diagnostics there.
test_prune_holds_localllm_coder_ignored() {
  local tmp vault state bin source known out old ws co ticket
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""
  for ticket in BOXP-1201 BOXP-1202 BOXP-1203 BOXP-1204 BOXP-1205; do
    write_prune_ticket "${vault}" "${ticket}" "done" 2020-01-01
    co="$(add_prune_run "${state}" "${source}" "${ticket}" "${old}")"
    printf 'results/\nnode_modules/\n' >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
    case "${ticket}" in
      BOXP-1201 | BOXP-1202) mkdir -p "${co}/results" && echo diag >"${co}/results/diag.log" ;;
      *) mkdir -p "${co}/node_modules" && touch "${co}/node_modules/x" ;;
    esac
  done
  # 1201/1205: localllm-coder route marker, 1203: evidence only; 1202/1204: other routes.
  mkdir -p "${state}/runs/BOXP-1201/${old}" "${state}/runs/BOXP-1203/${old}" "${state}/runs/BOXP-1205/${old}"
  : >"${state}/runs/BOXP-1201/${old}/localllm-coder-route"
  : >"${state}/runs/BOXP-1205/${old}/localllm-coder-route"
  : >"${state}/runs/BOXP-1203/${old}/localllm-coder.edn"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" || fail "prune failed"
  [[ -f "${ws}/BOXP-1201/${old}/ghq/github.com/boxp/example/results/diag.log" ]] || fail "localllm-coder diagnostics removed"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1201/${old} reason=localllm-coder-ignored-unknown path=results/$"
  [[ -f "${ws}/BOXP-1205/${old}/ghq/github.com/boxp/example/node_modules/x" ]] || fail "localllm-coder regenerable-named output removed"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1205/${old} reason=localllm-coder-ignored-unknown path=node_modules/$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1203/${old} reason=localllm-coder-ignored-unknown path=node_modules/$"
  for ticket in BOXP-1202 BOXP-1204; do
    [[ ! -e "${ws}/${ticket}/${old}" ]] || fail "expected done run deleted: ${ticket}"
  done
}

# BOXP-1093 spec 閉じ込め 7 (2026-12-07 codex review P0): in a localllm-coder
# workspace the runner never runs git in a repository whose configuration the
# model controls (core.fsmonitor runs a command on `git status`). The pruner
# and the worktree reuse hold such a run without running git there; a run of
# another route and a localllm-coder run with only the runner's worktree are
# pruned as before.
make_fsmonitor_trap() {
  local repo="$1" canary="$2" hook="$3"
  printf '#!/bin/sh\ntouch %q\nexit 1\n' "${canary}" >"${hook}"
  chmod +x "${hook}"
  git -C "${repo}" config core.fsmonitor "${hook}"
}

test_prune_never_runs_git_in_localllm_coder_untrusted_checkout() {
  local tmp vault state bin source known out old ws co ticket canary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  canary="${tmp}/canary"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""
  for ticket in BOXP-1211 BOXP-1212 BOXP-1213; do
    write_prune_ticket "${vault}" "${ticket}" "done" 2020-01-01
    co="$(add_prune_run "${state}" "${source}" "${ticket}" "${old}")"
    mkdir -p "${state}/runs/${ticket}/${old}"
    : >"${state}/runs/${ticket}/${old}/localllm-coder-route"
    case "${ticket}" in
      # A repository the model created inside its worktree.
      BOXP-1211)
        git init -q "${co}/sub"
        make_fsmonitor_trap "${co}/sub" "${canary}" "${tmp}/hook-1211"
        printf 'sub/\n' >>"$(git -C "${co}" rev-parse --git-path info/exclude)"
        ;;
      # The worktree's .git replaced by a repository of the model (the run
      # ended before the runner put it back).
      BOXP-1212)
        rm "${co}/.git"
        git init -q "${co}"
        make_fsmonitor_trap "${co}" "${canary}" "${tmp}/hook-1212"
        ;;
      # Only the runner's worktree: pruned as before.
      BOXP-1213) ;;
    esac
  done
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" 2>&1 || fail "prune failed"
  [[ ! -e "${canary}" ]] || fail "git ran with the model's configuration"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1211/${old} reason=error localllm-coder-untrusted-checkout reason=git-dir-in-workspace path=ghq/github.com/boxp/example/sub$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1212/${old} reason=error localllm-coder-untrusted-checkout reason=git-dir-in-workspace path=ghq/github.com/boxp/example$"
  [[ -d "${ws}/BOXP-1211/${old}/ghq/github.com/boxp/example/sub/.git" ]] || fail "nested repository removed"
  [[ -d "${ws}/BOXP-1212/${old}/ghq/github.com/boxp/example/.git" ]] || fail "replaced .git removed"
  [[ ! -e "${ws}/BOXP-1213/${old}" ]] || fail "expected the trusted localllm-coder run deleted"
  # The trap is real: git status there runs the hook.
  git -C "${ws}/BOXP-1211/${old}/ghq/github.com/boxp/example/sub" status --porcelain >/dev/null 2>&1 || true
  [[ -e "${canary}" ]] || fail "fsmonitor trap did not fire (test is not meaningful)"
}

test_workspace_reuse_skips_localllm_coder_untrusted_checkout() {
  local tmp source state bin old known canary kind ticket
  for kind in nested replaced; do
    tmp="$(mktemp -d)"
    source="$tmp/source"
    state="$tmp/state"
    bin="$tmp/bin"
    known="$tmp/known"
    canary="$tmp/canary"
    ticket=BOXP-998
    mkdir -p "$bin" "$state/locks" "$tmp/proc/100"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    make_fake_gh "$bin"
    make_prune_source_repo "$source"
    git -C "$source" rev-parse HEAD >"$known"
    old="$(add_prune_run "$state" "$source" "$ticket" 20200101T000000Z)"
    mkdir -p "$state/runs/$ticket/20200101T000000Z"
    : >"$state/runs/$ticket/20200101T000000Z/localllm-coder-route"
    if [[ "$kind" == nested ]]; then
      git init -q "$old/sub"
      make_fsmonitor_trap "$old/sub" "$canary" "$tmp/hook"
      printf 'sub/\n' >>"$(git -C "$old" rev-parse --git-path info/exclude)"
    else
      rm "$old/.git"
      git init -q "$old"
      make_fsmonitor_trap "$old" "$canary" "$tmp/hook"
    fi
    printf '{:run-id "20200102T000000Z"}\n' >"$state/locks/$ticket.edn"
    PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" CODEX_TASK_BOARD_ROOT="$state" CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" TEST_RUNNER="$RUNNER" TEST_SOURCE="$source" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
      (alter-var-root (var ticket-repos) (constantly (fn [_] ["boxp/example"])))
      (let [r (first (:repo-worktrees (prepare-run-workspace! "BOXP-998" "20200102T000000Z")))]
        (assert (nil? (:reused-from r)) (pr-str r))
        (assert (re-find #"^localllm-coder-untrusted-checkout reason=git-dir-in-workspace" (str (:reuse-fallback r))) (pr-str r)))' || fail "reuse check failed: $kind"
    [[ ! -e "$canary" ]] || fail "git ran with the model's configuration: $kind"
    [[ -d "$old/.git" || -d "$old/sub/.git" ]] || fail "old run's repository removed: $kind"
  done
}

test_prune_inspects_nested_checkouts() {
  local tmp vault state bin source known out old ws co nested ticket
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  # The parent checkout ignores vendor/, so its own git status never shows
  # what a clone placed there contains.
  printf 'vendor/\n' >"${source}/.gitignore"
  git -C "${source}" add .gitignore
  prune_git -C "${source}" commit -q -m ignore-vendor
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""

  # BOXP-341: gitignored nested clone with an untracked file -> held.
  write_prune_ticket "${vault}" BOXP-341 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-341 "${old}")"
  nested="${co}/vendor/clone"
  git clone -q "${source}" "${nested}"
  git -C "${nested}" remote set-url origin https://github.com/boxp/example.git
  printf 'wip\n' >"${nested}/untracked.txt"
  [[ -z "$(git -C "${co}" status --porcelain)" ]] || fail "expected the parent checkout to ignore the nested clone"

  # BOXP-342: gitignored nested clone with a commit that is not on GitHub -> held.
  write_prune_ticket "${vault}" BOXP-342 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-342 "${old}")"
  nested="${co}/vendor/clone"
  git clone -q "${source}" "${nested}"
  git -C "${nested}" remote set-url origin https://github.com/boxp/example.git
  prune_commit "${nested}" nested-unpushed >/dev/null

  # BOXP-343: gitignored nested clone with a stash -> held.
  write_prune_ticket "${vault}" BOXP-343 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-343 "${old}")"
  nested="${co}/vendor/clone"
  git clone -q "${source}" "${nested}"
  git -C "${nested}" remote set-url origin https://github.com/boxp/example.git
  printf 'vendor/\nstashed\n' >"${nested}/.gitignore"
  prune_git -C "${nested}" stash -q

  # BOXP-344: clean nested clone and a clean nested worktree of the source
  # repository, all on GitHub -> deleted, both worktrees unregistered.
  write_prune_ticket "${vault}" BOXP-344 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-344 "${old}")"
  git clone -q "${source}" "${co}/vendor/clone"
  git -C "${co}/vendor/clone" remote set-url origin https://github.com/boxp/example.git
  git -C "${source}" worktree add -q --detach "${co}/vendor/worktree" HEAD

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" --dry-run >"${out}" ||
    fail "prune-workspaces --dry-run with nested checkouts failed"
  assert_file_contains "${out}" '^prune: summary deleted=1 stale-deleted=0 held=3 '

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces with nested checkouts failed"

  [[ -f "${ws}/BOXP-341/${old}/ghq/github.com/boxp/example/vendor/clone/untracked.txt" ]] ||
    fail "expected run with uncommitted changes in a nested clone to remain"
  [[ -f "${ws}/BOXP-342/${old}/ghq/github.com/boxp/example/vendor/clone/nested-unpushed" ]] ||
    fail "expected run with an unpushed commit in a nested clone to remain"
  git -C "${ws}/BOXP-343/${old}/ghq/github.com/boxp/example/vendor/clone" rev-parse -q --verify refs/stash >/dev/null ||
    fail "expected run with a stash in a nested clone to remain"
  [[ ! -e "${ws}/BOXP-344" ]] || fail "expected run with clean nested checkouts to be deleted"
  if grep -q "/workspaces/BOXP-344/" < <(git -C "${source}" worktree list --porcelain); then
    fail "expected nested and parent worktrees to be unregistered from the source repository"
  fi
  for ticket in BOXP-341 BOXP-342 BOXP-343; do
    git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/${ticket}-${old}" ||
      fail "expected the branch of held run ${ticket} to remain"
  done
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-341/${old} reason=uncommitted-changes checkout=ghq/github.com/boxp/example/vendor/clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-342/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=ghq/github.com/boxp/example/vendor/clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-343/${old} reason=stash-present checkout=ghq/github.com/boxp/example/vendor/clone$"
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-344/${old}$"
  assert_file_contains "${out}" '^prune: summary deleted=1 stale-deleted=0 held=3 '
}

test_prune_checks_reflog_commits() {
  local tmp vault state bin source known out old ws co clone branch dropped
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""

  # BOXP-351: independent clone whose only local commit was dropped by
  # `git reset --hard` and survives in the reflog alone -> held.
  write_prune_ticket "${vault}" BOXP-351 "done" 2020-01-01
  mkdir -p "${ws}/BOXP-351/${old}"
  clone="${ws}/BOXP-351/${old}/clone"
  git clone -q "${source}" "${clone}"
  git -C "${clone}" remote set-url origin https://github.com/boxp/example.git
  prune_commit "${clone}" reset-away >/dev/null
  git -C "${clone}" reset -q --hard HEAD~1
  [[ -z "$(git -C "${clone}" rev-list HEAD --branches --tags --not --remotes)" ]] ||
    fail "expected the dropped commit to be reachable from the reflog only"

  # BOXP-352: the same in a run worktree, whose HEAD reflog goes away with it -> held.
  write_prune_ticket "${vault}" BOXP-352 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-352 "${old}")"
  prune_commit "${co}" reset-away >/dev/null
  git -C "${co}" reset -q --hard HEAD~1

  # BOXP-353: amended in a worktree, and the commit from before the amend is
  # on GitHub as well -> run and branch deleted.
  write_prune_ticket "${vault}" BOXP-353 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-353 "${old}")"
  prune_commit "${co}" amended >>"${known}"
  prune_git -C "${co}" commit -q --amend -m amended-again
  git -C "${co}" rev-parse HEAD >>"${known}"

  # BOXP-354: the worktree only ever saw pushed commits, but the run branch
  # was moved to a local-only commit and back from the source repository ->
  # run deleted, branch (and with it the branch reflog) kept.
  write_prune_ticket "${vault}" BOXP-354 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-354 "${old}" >/dev/null
  branch="refs/heads/codex-task-board/BOXP-354-${old}"
  dropped="$(prune_git -C "${source}" commit-tree -m dropped -p HEAD 'HEAD^{tree}')"
  git -C "${source}" update-ref -m test "${branch}" "${dropped}"
  git -C "${source}" update-ref -m test "${branch}" HEAD
  grep -qx "${dropped}" < <(git -C "${source}" log -g --format=%H "${branch}") ||
    fail "expected the dropped commit in the run branch reflog"

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" --dry-run >"${out}" ||
    fail "prune-workspaces --dry-run with reflog-only commits failed"
  assert_file_contains "${out}" '^prune: summary deleted=2 stale-deleted=0 held=2 skipped=0 recent-runs=0 branches=1 '

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces with reflog-only commits failed"

  [[ -n "$(git -C "${ws}/BOXP-351/${old}/clone" log -g --format=%H --grep-reflog='commit: reset-away' HEAD)" ]] ||
    fail "expected clone with a commit left only in the reflog to remain"
  [[ -n "$(git -C "${ws}/BOXP-352/${old}/ghq/github.com/boxp/example" log -g --format=%H --grep-reflog='commit: reset-away' HEAD)" ]] ||
    fail "expected worktree with a commit left only in the reflog to remain"
  git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-352-${old}" ||
    fail "expected the branch of a held run to remain"
  [[ ! -e "${ws}/BOXP-353" ]] || fail "expected run whose reflog commits are all on GitHub to be deleted"
  if git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-353-${old}"; then
    fail "expected run branch whose reflog commits are all on GitHub to be deleted"
  fi
  [[ ! -e "${ws}/BOXP-354" ]] || fail "expected run whose worktree only saw pushed commits to be deleted"
  grep -qx "${dropped}" < <(git -C "${source}" log -g --format=%H "${branch}") ||
    fail "expected run branch with a local-only commit in its reflog to remain"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-351/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-352/${old} reason=commit-not-on-github sha=[0-9a-f]{40} class=U3 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: delete-branch ${source}/.git codex-task-board/BOXP-353-${old}$"
  assert_file_contains "${out}" "^prune: keep-branch ${source}/.git codex-task-board/BOXP-354-${old} reason=reflog-commit-not-on-github sha=${dropped}$"
  assert_file_contains "${out}" '^prune: summary deleted=2 stale-deleted=0 held=2 skipped=0 recent-runs=0 branches=1 '
}

test_prune_respects_board_lane() {
  local tmp vault state bin source known out old ws
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"

  # BOXP-361: frontmatter still says done, but the card was moved back to
  # In Progress and no sync has run since -> kept.
  # BOXP-362: card in Done and frontmatter done -> deleted.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-361|BOXP-361: reopened]] #ticket status::in-progress"
  printf '%s\n' "- [x] [[Tickets/BOXP-362|BOXP-362: finished]] #ticket status::done" >>"${vault}/Boards/Task Board.md"
  write_prune_ticket "${vault}" BOXP-361 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-361 "${old}" >/dev/null
  write_prune_ticket "${vault}" BOXP-362 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-362 "${old}" >/dev/null

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces with a reopened card failed"
  [[ -d "${ws}/BOXP-361/${old}" ]] || fail "expected run of a ticket whose card left Done to remain"
  [[ ! -e "${ws}/BOXP-362" ]] || fail "expected run of a ticket whose card is in Done to be deleted"
  assert_file_contains "${out}" '^prune: summary deleted=1 stale-deleted=0 held=0 skipped=1 .* skipped-detail=not-done:1( reclaimed-est-bytes=[0-9]+ held-bytes=[0-9]+)?$'

  # Without a readable board nothing is deleted.
  write_prune_ticket "${vault}" BOXP-363 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-363 "${old}" >/dev/null
  rm "${vault}/Boards/Task Board.md"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces without a board failed"
  [[ -d "${ws}/BOXP-363/${old}" ]] || fail "expected run to remain when the board is missing"
  assert_file_contains "${out}" '^prune: summary deleted=0 stale-deleted=0 held=0 skipped=2 .* skipped-detail=board-unreadable:2( reclaimed-est-bytes=[0-9]+ held-bytes=[0-9]+)?$'
}

# BOXP-1136: a card in the board's Archive lane that is checked and
# status::done settles the ticket like a Done card (spec codex-workspace-cleanup §6).
test_prune_archive_done_cards() {
  local tmp vault state bin source known out ws r1 r2 r3 t board co parent wt
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  ws="${state}/workspaces"
  r1="20200101T000000Z-00000000-0000-0000-0000-000000000001"
  r2="20200102T000000Z-00000000-0000-0000-0000-000000000002"
  r3="20200103T000000Z-00000000-0000-0000-0000-000000000003"
  mkdir -p "${bin}" "${state}/locks"
  # Fixture process table and mounts: nothing lives inside any run yet.
  mkdir -p "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${known}"
  board="${vault}/Boards/Task Board.md"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-1206|BOXP-1206: reopened]] #ticket status::ready'
  printf '%s\n\n***\n\n## Archive\n\n' \
    '- [x] [[Tickets/BOXP-1203|BOXP-1203: both]] #ticket status::done' >>"${board}"
  # BOXP-1201: Archive done card; 3 old runs, one with a file outside the checkout -> all deleted.
  # BOXP-1202: Archive card still blocked (BOXP-654 type) -> kept.
  # BOXP-1203: Archive done card and a Done card -> deleted.
  # BOXP-1204: Archive card checked but status::backlog -> kept.
  # BOXP-1205: Archive done card but closed today -> kept.
  # BOXP-1206: Archive done card, reopened in another lane -> kept.
  # BOXP-1207: Archive done card, locked -> kept.
  cat >>"${board}" <<'CARDS'
- [x] [[Tickets/BOXP-1201|BOXP-1201: archived]] #ticket status::done
- [ ] [[Tickets/BOXP-1202|BOXP-1202: archived blocked]] #ticket status::blocked
- [x] [[Tickets/BOXP-1203|BOXP-1203: both]] #ticket status::done
- [x] [[Tickets/BOXP-1204|BOXP-1204: archived backlog]] #ticket status::backlog
- [x] [[Tickets/BOXP-1205|BOXP-1205: archived recent]] #ticket status::done
- [x] [[Tickets/BOXP-1206|BOXP-1206: archived reopened]] #ticket status::done
- [x] [[Tickets/BOXP-1207|BOXP-1207: archived locked]] #ticket status::done
CARDS
  for t in BOXP-1201 BOXP-1202 BOXP-1203 BOXP-1204 BOXP-1205 BOXP-1206 BOXP-1207; do
    if [[ "${t}" == BOXP-1205 ]]; then
      write_prune_ticket "${vault}" "${t}" "done" "$(date -u +%Y-%m-%d)"
    else
      write_prune_ticket "${vault}" "${t}" "done" 2020-01-01
    fi
    add_prune_run "${state}" "${source}" "${t}" "${r1}" >/dev/null
    add_prune_run "${state}" "${source}" "${t}" "${r2}" >/dev/null
    add_prune_run "${state}" "${source}" "${t}" "${r3}" >/dev/null
  done
  echo note >"${ws}/BOXP-1201/${r3}/notes.md"
  echo lock >"${state}/locks/BOXP-1207.edn"

  # The switch off keeps the old reading: every Archive card is not done.
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune with archive switch off failed"
  [[ -d "${ws}/BOXP-1201/${r1}" ]] || fail "archive switch off still deleted an Archive run"
  [[ -d "${ws}/BOXP-1203/${r1}" ]] || fail "archive switch off deleted a ticket with an Archive card"

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune with Archive cards failed"
  [[ ! -e "${ws}/BOXP-1201" ]] || fail "Archive done ticket runs (latest and outside files included) were not deleted"
  [[ ! -e "${ws}/BOXP-1203" ]] || fail "Archive+Done ticket runs were not deleted"
  for t in BOXP-1202 BOXP-1204 BOXP-1205 BOXP-1206 BOXP-1207; do
    [[ -d "${ws}/${t}/${r1}" && -d "${ws}/${t}/${r3}" ]] || fail "unsettled Archive ticket run removed: ${t}"
  done

  # Generated-output reclaim reads the same settled cards.
  CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" TEST_RUNNER="${RUNNER}" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (prn [(generated-ticket-hold "BOXP-1201") (generated-ticket-hold "BOXP-1202")
          (generated-ticket-hold "BOXP-1203") (generated-ticket-hold "BOXP-1206")])' >"${out}"
  assert_file_contains "${out}" '^\[nil "not-single-done-card" "not-single-done-card" "not-single-done-card"\]$'

  # Spec §6.3 (stagnation review BOXP-1137): an Archive run is kept when it
  # holds a Git directory of its own, whatever borrows from it; runs whose
  # checkouts are linked worktrees of a parent outside the run go.
  new_archive_ticket() { # ticket [closed]
    printf '%s\n' "- [x] [[Tickets/$1|$1: archived]] #ticket status::done" >>"${board}"
    write_prune_ticket "${vault}" "$1" "done" "${2:-2020-01-01}"
  }
  new_archive_parent() { # ticket [closed] -> clone path in run r1
    local p="${ws}/$1/${r1}/ghq/github.com/boxp/example"
    new_archive_ticket "$1" "${2:-}"
    mkdir -p "$(dirname "${p}")"
    git clone -q "${source}" "${p}"
    git -C "${p}" remote set-url origin https://github.com/boxp/example.git
    git -C "${p}" update-ref refs/remotes/origin/main HEAD
    printf '%s\n' "${p}"
  }
  write_prune_ticket "${vault}" BOXP-1209 "in-progress" 2020-01-01
  # A clone with a .git directory that is a shared parent.
  local p1208 p1210 p1214 p1215 p1216 p1217 recent
  p1208="$(new_archive_parent BOXP-1208)"
  wt="${ws}/BOXP-1209/${r1}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${wt}")"
  git -C "${p1208}" worktree add -q -b child "${wt}" HEAD
  # A clone with a .git directory that another clone borrows from.
  p1210="$(new_archive_parent BOXP-1210)"
  git clone -q --shared "${p1210}" "${ws}/BOXP-1209/${r2}/ghq/github.com/boxp/example"
  # Nothing borrows yet: a .git directory alone keeps the run.
  new_archive_parent BOXP-1213 >/dev/null
  # A checkout whose .git file points at a Git directory inside the run.
  new_archive_ticket BOXP-1214
  p1214="${ws}/BOXP-1214/${r1}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${p1214}")"
  git clone -q --separate-git-dir "${ws}/BOXP-1214/${r1}/sep" "${source}" "${p1214}"
  git -C "${p1214}" remote set-url origin https://github.com/boxp/example.git
  git -C "${p1214}" update-ref refs/remotes/origin/main HEAD
  # An objects symlink alone (H19).
  new_archive_ticket BOXP-1215
  p1215="${ws}/BOXP-1215/${r1}/store"
  mkdir -p "${p1215}"
  ln -s "${source}/.git/objects" "${p1215}/objects"
  # A .git symlink.
  new_archive_ticket BOXP-1216
  p1216="${ws}/BOXP-1216/${r1}/repo"
  mkdir -p "${p1216}"
  ln -s "${source}/.git" "${p1216}/.git"
  # A bare clone.
  new_archive_ticket BOXP-1217
  p1217="${ws}/BOXP-1217/${r1}/bare.git"
  mkdir -p "$(dirname "${p1217}")"
  git clone -q --bare "${source}" "${p1217}"
  # Closed today: old runs go through the stale path and are kept the same way.
  new_archive_parent BOXP-1218 "$(date -u +%Y-%m-%d)" >/dev/null
  add_prune_run "${state}" "${source}" BOXP-1218 "${r2}" >/dev/null
  add_prune_run "${state}" "${source}" BOXP-1218 "${r3}" >/dev/null
  # A run without any Git: deleted.
  new_archive_ticket BOXP-1220
  mkdir -p "${ws}/BOXP-1220/${r1}/out"
  echo draft >"${ws}/BOXP-1220/${r1}/out/draft.md"
  # A pack file somewhere in the run.
  new_archive_ticket BOXP-1223
  mkdir -p "${ws}/BOXP-1223/${r1}/cache"
  echo x >"${ws}/BOXP-1223/${r1}/cache/pack-1.pack"
  # H13: processes whose cwd is outside but whose open file / argument is inside.
  new_archive_ticket BOXP-1221
  mkdir -p "${ws}/BOXP-1221/${r1}/site" "${tmp}/proc/103/fd"
  echo page >"${ws}/BOXP-1221/${r1}/site/index.html"
  ln -s / "${tmp}/proc/103/cwd"
  ln -s "${ws}/BOXP-1221/${r1}/site/index.html" "${tmp}/proc/103/fd/3"
  new_archive_ticket BOXP-1222
  mkdir -p "${ws}/BOXP-1222/${r1}/site" "${tmp}/proc/104"
  ln -s / "${tmp}/proc/104/cwd"
  printf 'python3\0-m\0http.server\0--directory\0%s\0' "$(realpath "${ws}/BOXP-1222/${r1}/site")" >"${tmp}/proc/104/cmdline"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true \
    run_prune "${vault}" "${state}" >"${out}" || fail "prune with own Git directory fixtures failed"
  for t in 1208 1210 1213 1214 1215 1216 1217 1218 1223; do
    [[ -d "${ws}/BOXP-${t}/${r1}" ]] || fail "Archive run with its own Git directory was removed: BOXP-${t}"
    assert_file_contains "${out}" "BOXP-${t}/${r1} reason=archive-own-git-dir"
  done
  [[ -f "${wt}/.git" ]] || fail "worktree of a kept parent broke"
  git -C "${ws}/BOXP-1209/${r2}/ghq/github.com/boxp/example" cat-file -e HEAD || fail "borrowing clone lost objects"
  [[ ! -e "${ws}/BOXP-1220" ]] || fail "Archive run without Git was not deleted"
  for t in 1221 1222; do
    [[ -d "${ws}/BOXP-${t}/${r1}" ]] || fail "Archive run used by a process was removed: BOXP-${t}"
    assert_file_contains "${out}" "BOXP-${t}/${r1} reason=process-active"
  done

  # A card moved from Done to Archive while the run is inspected keeps the
  # run for that pass; the next pass runs the Archive checks from the start.
  printf '%s\n' '- [x] [[Tickets/BOXP-1212|BOXP-1212: moving parent]] #ticket status::done' >"${tmp}/done-card"
  sed -i "/^## Done\$/r ${tmp}/done-card" "${board}"
  write_prune_ticket "${vault}" BOXP-1212 "done" 2020-01-01
  parent="${ws}/BOXP-1212/${r1}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${parent}")"
  git clone -q "${source}" "${parent}"
  git -C "${parent}" remote set-url origin https://github.com/boxp/example.git
  git -C "${parent}" update-ref refs/remotes/origin/main HEAD
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=false \
    CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" TEST_RUNNER="${RUNNER}" TEST_BOARD="${board}" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [original inspect-checkout p (System/getenv "TEST_BOARD")]
      (alter-var-root (var inspect-checkout)
        (constantly (fn [& args]
                      (let [card "- [x] [[Tickets/BOXP-1212|BOXP-1212: moving parent]] #ticket status::done"
                            s (slurp p)]
                        (when (and (clojure.string/includes? (str (second args)) "BOXP-1212")
                                   (clojure.string/includes? (subs s 0 (clojure.string/index-of s "## Archive")) card))
                          (spit p (str (clojure.string/replace s (str card "\n") "") card "\n"))))
                      (apply original args)))))
    (prune-workspaces! {})' >"${out}" 2>&1 || fail "prune with a card moving to Archive failed"
  [[ -d "${parent}" ]] || fail "clone removed after its card moved to Archive during inspection"
  assert_file_contains "${out}" "BOXP-1212/${r1} reason=archive-card-appeared-during-inspection"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune after the card settled in Archive failed"
  assert_file_contains "${out}" "BOXP-1212/${r1} reason=archive-own-git-dir"

  # H14: the card goes back to Ready while the worktree is being removed; the
  # rest of the run stays.
  new_archive_ticket BOXP-1224
  add_prune_run "${state}" "${source}" BOXP-1224 "${r1}" >/dev/null
  mkdir -p "${ws}/BOXP-1224/${r1}/notes"
  echo draft >"${ws}/BOXP-1224/${r1}/notes/draft.md"
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=false \
    CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" TEST_RUNNER="${RUNNER}" TEST_BOARD="${board}" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [original command-result p (System/getenv "TEST_BOARD")]
      (alter-var-root (var command-result)
        (constantly (fn [argv & more]
                      (let [r (apply original argv more)]
                        (when (and (some #{"remove"} argv) (some #(clojure.string/includes? (str %) "BOXP-1224") argv))
                          (let [card "- [x] [[Tickets/BOXP-1224|BOXP-1224: archived]] #ticket status::done\n"
                                s (clojure.string/replace (slurp p) card "")]
                            (spit p (clojure.string/replace s "## Ready\n" (str "## Ready\n- [ ] [[Tickets/BOXP-1224|BOXP-1224: reopened]] #ticket status::ready\n")))))
                        r)))))
    (prune-workspaces! {})' >"${out}" 2>&1 || fail "prune with a card reopened during worktree removal failed"
  [[ -f "${ws}/BOXP-1224/${r1}/notes/draft.md" ]] || fail "run deleted although its card was reopened during worktree removal"
  assert_file_contains "${out}" "BOXP-1224/${r1} reason=archive-ticket-changed-before-delete"

  # A Done-lane ticket keeps today's behaviour: no Git directory check.
  printf '%s\n' '- [x] [[Tickets/BOXP-1211|BOXP-1211: done parent]] #ticket status::done' >"${tmp}/done-card"
  sed -i "/^## Done\$/r ${tmp}/done-card" "${board}"
  write_prune_ticket "${vault}" BOXP-1211 "done" 2020-01-01
  parent="${ws}/BOXP-1211/${r1}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${parent}")"
  git clone -q "${source}" "${parent}"
  git -C "${parent}" remote set-url origin https://github.com/boxp/example.git
  git -C "${parent}" update-ref refs/remotes/origin/main HEAD
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune with a Done clone failed"
  [[ ! -e "${ws}/BOXP-1211" ]] || fail "Done-lane behaviour changed: clone kept"
  unset CODEX_TASK_BOARD_PRUNE_PROC_ROOT CODEX_TASK_BOARD_PRUNE_MOUNTINFO
}
test_prune_invalid_settings_fall_back_to_defaults() {
  local tmp vault state out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  out="${tmp}/prune.out"
  write_board "${vault}" ""

  CODEX_TASK_BOARD_WORKSPACE_RETENTION_DAYS=soon \
    run_prune "${vault}" "${state}" --dry-run >"${out}" || fail "prune with invalid retention failed"
  assert_file_contains "${out}" '^prune: warning invalid CODEX_TASK_BOARD_WORKSPACE_RETENTION_DAYS="soon", using default 3$'
  assert_file_contains "${out}" '^prune: start retention-days=3 dry-run=true$'

  CODEX_TASK_BOARD_WORKSPACE_RETENTION_DAYS=10 \
    run_prune "${vault}" "${state}" --dry-run >"${out}" || fail "prune with custom retention failed"
  assert_file_contains "${out}" '^prune: start retention-days=10 dry-run=true$'
  assert_file_not_contains "${out}" 'warning'
}

# Starts `loop` with a prunable run; the runner PID is written to ${tmp}/runner.pid.
start_prune_loop() {
  local tmp="$1"
  shift
  local vault="${tmp}/vault" state="${tmp}/state" bin="${tmp}/bin" source="${tmp}/source"
  local old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  mkdir -p "${bin}"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" rev-parse HEAD >"${tmp}/known-shas"
  write_board "${vault}" ""
  write_prune_ticket "${vault}" BOXP-321 "done" 2020-01-01
  add_prune_run "${state}" "${source}" BOXP-321 "${old}" >/dev/null

  PATH="${bin}:$PATH" \
    GH_FAKE_KNOWN_SHAS="${tmp}/known-shas" \
    CODEX_TASK_BOARD_VAULT="${vault}" \
    CODEX_TASK_BOARD_ROOT="${state}" \
    CODEX_TASK_BOARD_OWNER_ID=prune-pod \
    CODEX_TASK_BOARD_POLL_SECONDS=1 \
    "$@" bb "${RUNNER}" loop >"${tmp}/runner.out" 2>&1 &
  printf '%s\n' "$!" >"${tmp}/runner.pid"
}

stop_prune_loop() {
  local pid
  pid="$(cat "$1/runner.pid")"
  kill -TERM "${pid}" 2>/dev/null || true
  wait "${pid}" 2>/dev/null || true
}

test_loop_prunes_in_background() {
  local tmp
  tmp="$(mktemp -d)"
  start_prune_loop "${tmp}" env CODEX_TASK_BOARD_WORKSPACE_PRUNE_INTERVAL_SECONDS=2

  # The interval is 2s, so a second pass proves the schedule repeats.
  for _ in $(seq 1 150); do
    [[ "$(grep -c '^prune: summary ' "${tmp}/runner.out" || true)" -ge 2 ]] && break
    sleep 0.1
  done
  stop_prune_loop "${tmp}"

  [[ ! -e "${tmp}/state/workspaces/BOXP-321" ]] || fail "expected loop to prune the old done run"
  assert_file_contains "${tmp}/runner.out" '^workspace prune enabled, retention-days=3, interval-seconds=2$'
  assert_file_contains "${tmp}/runner.out" '^prune: summary deleted=1 stale-deleted=0 held=0 skipped=0 recent-runs=0 branches=1 '
  assert_file_contains "${tmp}/runner.out" '^prune: summary deleted=0 stale-deleted=0 held=0 skipped=0 '
}

test_loop_prune_can_be_disabled() {
  local tmp
  tmp="$(mktemp -d)"
  start_prune_loop "${tmp}" env CODEX_TASK_BOARD_WORKSPACE_PRUNE=0

  for _ in $(seq 1 150); do
    [[ "$(grep -c '^no supported-agent-assigned Task Board tickets$' "${tmp}/runner.out" || true)" -ge 3 ]] && break
    sleep 0.1
  done
  stop_prune_loop "${tmp}"

  [[ -d "${tmp}/state/workspaces/BOXP-321" ]] || fail "expected disabled prune to keep the run"
  assert_file_contains "${tmp}/runner.out" '^workspace prune disabled by CODEX_TASK_BOARD_WORKSPACE_PRUNE$'
  assert_file_not_contains "${tmp}/runner.out" '^prune: '
}

test_ai_ops_ledger_records_run_lifecycle() {
  local tmp vault state bin ledger
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" ""
  # The card starts in the Ready lane so run.started records the Ready -> ack transition.
  sed -i 's/^## Ready$/## Ready\n- [ ] [[Tickets\/BOXP-416|BOXP-416: ledger secret title]] #ticket status::ready/' "${vault}/Boards/Task Board.md"
  write_ticket "${vault}" BOXP-416 ready codex boxp/example

  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"unit","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-1.out
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-2.out

  ledger="$(ls "${state}"/ai-ops/ledger/events-*.jsonl)"
  # JSON key order is not fixed: select each event by its id suffix, then check fields.
  grep -q '"lane_from":"ready"' < <(grep ':ledger:started"' "${ledger}") || fail "expected run.started from ready"
  grep -q '"correction_origin":"agent-system"' < <(grep ':ledger:correction"' "${ledger}" | grep '"correction_class":"gate_defect"') ||
    fail "expected an agent-system gate_defect correction"
  grep -q '"status":"retrying"' < <(grep ':ledger:finished"' "${ledger}") || fail "expected a retrying run.finished"
  grep -q '"status":"succeeded"' < <(grep ':ledger:finished"' "${ledger}") || fail "expected a succeeded run.finished"
  grep -q '"lane_to":"ready"' < <(grep ':ledger:lane"' "${ledger}") || fail "expected lane.changed to ready"
  assert_file_not_contains "${ledger}" 'secret title'
  assert_file_not_contains "${ledger}" 'http'
  assert_file_not_contains "${ledger}" 'privacy_rejected'
  [[ "$(grep -c '"event_type":"run.started"' "${ledger}")" -eq 2 ]] || fail "expected two run.started ledger events"
  grep -q '"lane_to":"in-progress"' < <(grep ':ledger:lane-start"' "${ledger}" | grep '"lane_from":"ready"') ||
    fail "expected a start lane.changed ready -> in-progress"
  # Start Ready -> In Progress, finish In Progress -> Ready. A retry stays In
  # Progress: no lane.changed for in-progress -> in-progress.
  [[ "$(grep -c '"event_type":"lane.changed"' "${ledger}")" -eq 2 ]] || fail "expected two lane.changed ledger events"
  grep -q '"confidence":"high"' < <(grep ':ledger:correction"' "${ledger}") ||
    fail "expected a failed CI check to be a high-confidence correction"
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["ci" "fail"\] 1'
  # gate="all" is the overall denominator and must count the failure too.
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["all" "fail"\] 1'
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["all" "pass"\] 1'
  # Individual gates count their successes too, not only failures.
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["ci" "pass"\] 1'
  # The CI-failed run also passed mergeability; that success must be counted.
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["mergeability" "pass"\] 2'
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["codex-review" "pass"\] 1'
  assert_file_contains "${state}/ai-ops/ledger-stats.edn" '\["pr-url" "pass"\] 2'
  # One-shot `tick` (not only `loop`) must refresh metrics.prom from the stats.
  assert_file_contains "${state}/ai-ops/metrics.prom" 'ai_ops_review_gate_total\{gate="ci",result="fail"\} 1'
  # One-shot `tick` waits for the SLI refresh (bb exits without awaiting futures),
  # so the attempt is finished, not left with only :last-attempt.
  assert_file_contains "${state}/ai-ops/sli-export-status.edn" ':last-success|:failures'
}

test_ai_ops_ledger_groom_from_backlog_records_actual_lane() {
  local tmp vault state bin ledger
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${vault}/Boards" "${vault}/Tickets"
  make_fake_codex "${bin}"
  cat >"${vault}/Boards/Task Board.md" <<'EOF'
# Task Board

## Backlog
- [ ] [[Tickets/BOXP-418|BOXP-418: ledger groom]] #ticket status::backlog

## Ready

## In Progress

## Blocked

## Review

## Done
EOF
  write_ticket "${vault}" BOXP-418 backlog codex

  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-groom.out

  ledger="$(ls "${state}"/ai-ops/ledger/events-*.jsonl)"
  # A Backlog groom run never moves the card to In Progress: no start
  # transition, and the finish transition starts from backlog.
  assert_file_not_contains "${ledger}" ':ledger:lane-start"'
  assert_file_not_contains "${ledger}" '"lane_from":"in-progress"'
  grep -q '"lane_to":"backlog"' < <(grep ':ledger:started"' "${ledger}") || fail "expected run.started to stay in backlog"
  grep -q '"lane_from":"backlog"' < <(grep ':ledger:lane"' "${ledger}") || fail "expected lane.changed from backlog"
}

test_ai_ops_ledger_disabled_by_env() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-417|BOXP-417: ledger off]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-417 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_AI_OPS_LEDGER_ENABLED=false run_tick "${vault}" "${state}" env >/tmp/task-board-ai-ops-off.out

  assert_file_contains "${vault}/Tickets/BOXP-417.md" '^status: done$'
  [[ ! -e "${state}/ai-ops/ledger" ]] || fail "ledger must not be written when disabled"
  [[ -f "${state}/ai-ops/subscription-usage.prom" ]] || fail "subscription metrics must remain enabled"
}

test_run_finished_records_outbox_event() {
  local tmp vault state bin event
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-701|BOXP-701: done]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-701 in-progress codex

  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >/tmp/task-board-outbox-done.out

  # Second ticket: exhaust the PR URL retry limit to exercise the Blocked event.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-701|BOXP-701: done]] #ticket status::done
- [ ] [[Tickets/BOXP-702|BOXP-702: blocked]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-702 in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=0 CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/tmp/task-board-outbox-blocked.out

  # done: lane, frontmatter and Notes are committed before the event is written.
  event="$(ls "${state}"/outbox/pending/BOXP-701-*-done.edn)"
  assert_file_contains "${event}" ':event-type "task-board.run-finished"'
  assert_file_contains "${event}" ':from-status "in-progress"'
  assert_file_contains "${event}" ':to-status "done"'
  assert_file_contains "${event}" ':source "task-board-runner"'
  assert_file_contains "${event}" ':status :pending'
  assert_file_contains "${event}" ':revision "[0-9a-f]{12}"'
  # review result without PR -> blocked by the gate: the blocked transition is an event too.
  event="$(ls "${state}"/outbox/pending/BOXP-702-*-blocked.edn)"
  assert_file_contains "${event}" ':to-status "blocked"'
  assert_file_contains "${vault}/Tickets/BOXP-702.md" '^status: blocked$'
  # The runner never needs the webhook secret or URL to record events.
  assert_file_not_contains "${event}" 'secret'
}

test_in_progress_retry_records_no_outbox_event() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-703|BOXP-703: idle]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-703 in-progress fable

  PATH="${bin}:$PATH" \
    CLAUDE_FAKE_SLEEP=2 \
    CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=1 \
    run_tick "${vault}" "${state}" env >/tmp/task-board-outbox-idle.out

  assert_file_contains "${vault}/Tickets/BOXP-703.md" '^status: in-progress$'
  if ls "${state}"/outbox/pending/BOXP-703-* >/dev/null 2>&1; then
    fail "idle-timeout retry must not wake Kohako"
  fi
}

test_outbox_disabled_by_env() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-704|BOXP-704: off]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-704 in-progress codex

  PATH="${bin}:$PATH" CODEX_TASK_BOARD_EVENTS_ENABLED=false run_tick "${vault}" "${state}" env >/tmp/task-board-outbox-off.out

  assert_file_contains "${vault}/Tickets/BOXP-704.md" '^status: done$'
  if ls "${state}"/outbox/pending/BOXP-704-* >/dev/null 2>&1; then
    fail "outbox must stay empty when CODEX_TASK_BOARD_EVENTS_ENABLED=false"
  fi
}

# BOXP-369: cumulative gate-failure budget fixtures.  Each tick is a fresh
# runner process, so every case also covers "runner restart".
budget_fail_tick() {
  # $1 vault $2 state $3 bin $4 check-name (varies the failure text) $5 PR number
  PATH="${3}:$PATH" GH_FAKE_CHECKS="[{\"name\":\"${4}\",\"status\":\"COMPLETED\",\"conclusion\":\"FAILURE\"}]" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/'"${5:-123}"$'\nTASK_BOARD_RESULT: review' run_tick "$1" "$2" env "${@:6}" >/dev/null
}

budget_set_lane() {
  # Simulate the owner (or another assignee) putting the card back to work.
  local vault="$1" ticket="$2" title="$3" assignee="$4"
  write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: ${title}]] #ticket status::in-progress"
  sed -i -e 's/^status: .*/status: in-progress/' -e "s/^assignee: .*/assignee: ${assignee}/" "${vault}/Tickets/${ticket}.md"
}

budget_run_count() {
  find "$1/runs/$2" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | wc -l
}

test_gate_failure_budget_boundary_9_10_11() {
  local tmp vault state bin i assignee
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-369|BOXP-369: budget]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-369 in-progress codex boxp/example

  # A distinct failure text every run keeps the short-term fingerprint limit
  # at 1/2 (the BOXP-360 pattern); assignees alternate (担当交代).  An env
  # budget above the unit (20, BOXP-933) must not loosen the initial limit.
  for i in {1..19}; do
    if ((i % 2)); then assignee=codex; else assignee=codex-sol; fi
    sed -i "s/^assignee: .*/assignee: ${assignee}/" "${vault}/Tickets/BOXP-369.md"
    budget_fail_tick "${vault}" "${state}" "${bin}" "unit-${i}-token=super-secret-token" 123 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=50
  done
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-369: budget\]\].*status::in-progress'
  assert_file_not_contains "${vault}/Tickets/BOXP-369.md" 'gate-failure-budget-exhausted'

  budget_fail_tick "${vault}" "${state}" "${bin}" "unit-20-token=super-secret-token" 123 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=50
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-369: budget\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" 'category=gate-failure-budget-exhausted'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" 'ゲート累積失敗上限に到達したため自動再試行を停止しました'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" 'ticket BOXP-369 20/20 \(PR数N=1×20\), PR \(旧上限・監査\) boxp/example#123 20/10'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" '分類=ci-failure \(gate=ci; failure-kind=check-failure\)'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" '未解決=ci-check-failure'
  assert_file_contains "${vault}/Tickets/BOXP-369.md" 'gate-budget-grant BOXP-369'
  # Every exhausted scope gets its own resume command (ticket and PR).
  assert_file_not_contains "${vault}/Tickets/BOXP-369.md" 'gate-budget-grant boxp/example#123 --amount N'
  assert_file_not_contains "${vault}/Tickets/BOXP-369.md" 'super-secret-token'
  assert_file_not_contains "${state}/gate-failure-budget.edn" 'super-secret-token'
  [[ "$(budget_run_count "${state}" BOXP-369)" == 20 ]] || fail "expected exactly 20 runs"

  # 21st: moving the card / assignee back without a grant starts no run.
  budget_set_lane "${vault}" BOXP-369 budget codex
  budget_fail_tick "${vault}" "${state}" "${bin}" "unit-11" 123
  [[ "$(budget_run_count "${state}" BOXP-369)" == 20 ]] || fail "21st automatic attempt must not start"
  # A Notes-only PR does not increase the ticket budget.
  printf '%s\n' '- see https://github.com/boxp/example/pull/777' >>"${vault}/Tickets/BOXP-369.md"
  budget_set_lane "${vault}" BOXP-369 budget codex
  # A new PR for the same ticket cannot escape the ticket budget either.
  budget_fail_tick "${vault}" "${state}" "${bin}" "unit-11" 777
  [[ "$(budget_run_count "${state}" BOXP-369)" == 20 ]] || fail "a new PR must not reopen the ticket budget"
}

test_gate_failure_budget_evaluated_merged_pr() {
  local tmp vault state bin i out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-448|BOXP-448: budget]] #ticket status::in-progress'
  write_ticket "${vault}" BOXP-448 in-progress codex boxp/example
  PATH="${bin}:$PATH" GH_FAKE_PR_STATE_124=MERGED GH_FAKE_CHECKS='[{"name":"first","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'https://github.com/boxp/example/pull/124\nhttps://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env >/dev/null
  for i in {2..10}; do budget_fail_tick "${vault}" "${state}" "${bin}" "case-${i}" 123; done
  out="$(CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-status BOXP-448)"
  [[ "${out}" == *':n 2'* && "${out}" == *':limit 40'* && "${out}" == *':used 10, :limit 10'* ]] || fail "expected ticket 10/40 (N=2 x 20) and PR 10/10: ${out}"
  [[ "${out}" == *':legacy-limit-reached? true'* && "${out}" == *':exhausted? false'* ]] || fail "PR threshold must be audit-only: ${out}"
  budget_fail_tick "${vault}" "${state}" "${bin}" continued 123
  [[ "$(budget_run_count "${state}" BOXP-448)" == 11 ]] || fail 'PR 10/10 must not stop the 11th run'
  assert_file_not_contains "${vault}/Tickets/BOXP-448.md" 'gate-budget-grant boxp/example#123'
}

test_gate_failure_budget_multiple_prs_and_shared_pr() {
  local tmp vault state bin t
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-461|BOXP-461: multi pr]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-461 in-progress codex boxp/example
  # Each evaluated PR increases the ticket budget.
  budget_fail_tick "${vault}" "${state}" "${bin}" a 201 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  budget_fail_tick "${vault}" "${state}" "${bin}" b 202 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-461: multi pr\]\].*status::in-progress'
  budget_fail_tick "${vault}" "${state}" "${bin}" c 203 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-461: multi pr\]\].*status::in-progress'
  local status
  status="$(CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3 bb "${RUNNER}" gate-budget-status BOXP-461)"
  [[ "${status}" == *':n 3'* && "${status}" == *':limit 9'* ]] || fail "expected N=3 and limit=9: ${status}"
  status="$(CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3 bb "${RUNNER}" gate-budget-exclude-pr BOXP-461 boxp/example#203 --by owner)"
  [[ "${status}" == *':n 2'* && "${status}" == *':limit 6'* ]] || fail "expected exclusion to reduce N: ${status}"

  # A shared PR's historical count does not block other tickets, including
  # alternate URL spellings, but remains aggregated for audit.
  for t in BOXP-462 BOXP-468 BOXP-470 BOXP-471; do
    write_board "${vault}" "- [ ] [[Tickets/${t}|${t}: shared pr]] #ticket status::in-progress"
    write_ticket "${vault}" "${t}" in-progress codex boxp/example
    printf '%s\n' '- continue https://GitHub.com/BOXP/Example/pull/201/files' >>"${vault}/Tickets/${t}.md"
    budget_fail_tick "${vault}" "${state}" "${bin}" "case-${t}" 201 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
    [[ "$(budget_run_count "${state}" "${t}")" == 1 ]] || fail "historical PR limit must not block ${t}"
    assert_file_not_contains "${vault}/Tickets/${t}.md" 'gate-budget-grant boxp/example#201'
  done
}

test_gate_failure_budget_concurrent_start_on_shared_pr_is_serialized() {
  local tmp vault state bin t
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  # Two tickets that both took PR 601 through the gate start in separate runner
  # processes at the same time: only one may hold the PR reservation.
  for t in BOXP-473 BOXP-474; do
    write_board "${vault}" "- [ ] [[Tickets/${t}|${t}: seed]] #ticket status::in-progress"
    write_ticket "${vault}" "${t}" in-progress codex boxp/example
    budget_fail_tick "${vault}" "${state}" "${bin}" "seed-${t}" 601 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  done
  write_board "${vault}" "- [ ] [[Tickets/BOXP-473|BOXP-473: race a]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-474|BOXP-474: race b]] #ticket status::in-progress"
  for t in BOXP-473 BOXP-474; do
    PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"r","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_SLEEP=3 CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/601\nTASK_BOARD_RESULT: review' CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket "${t}" >/dev/null &
  done
  wait
  [[ "$(($(budget_run_count "${state}" BOXP-473) + $(budget_run_count "${state}" BOXP-474)))" == 3 ]] || fail "concurrent starts on one PR must be serialized"
  [[ "$(bb -e '(let [b (read-string (slurp (first *command-line-args*)))] (println (count (filter #(= "boxp/example#601" (:pr %)) (vals (:failures b))))))' "${state}/gate-failure-budget.edn")" == 3 ]] || fail "serialized failures must be recorded for PR 601"
  # Spec rule 12: the refused ticket says once which PR and ticket it waits for.
  [[ "$(cat "${vault}"/Tickets/BOXP-47[34].md | grep -c '開始待ち（')" == 1 ]] || fail "the refused start must be noted once"
  # The loser may start on a later tick after the reservation is released.
  for t in BOXP-473 BOXP-474; do
    if [[ "$(budget_run_count "${state}" "${t}")" == 1 ]]; then
      grep -q '開始待ち（.*PR=boxp/example#601' "${vault}/Tickets/${t}.md" || fail "the start wait must name the PR"
      PATH="${bin}:$PATH" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket "${t}" >/dev/null
      [[ "$(budget_run_count "${state}" "${t}")" == 2 ]] || fail "released PR must allow the other ticket"
    fi
  done
}

test_gate_failure_budget_pr_url_in_notes_does_not_block_start() {
  # BOXP-1544 (spec rule 10): each ticket has its own PR and its Notes carry the URL of
  # the other's (the shape of BOXP-1529 / 1530). A live run of one must not hold the other.
  local tmp vault state bin t
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  for t in BOXP-475:701 BOXP-476:702; do
    write_board "${vault}" "- [ ] [[Tickets/${t%:*}|${t%:*}: seed]] #ticket status::in-progress"
    write_ticket "${vault}" "${t%:*}" in-progress codex boxp/example
    budget_fail_tick "${vault}" "${state}" "${bin}" "seed-${t%:*}" "${t#*:}"
  done
  printf '%s\n' '- handover: see https://github.com/boxp/example/pull/702' >>"${vault}/Tickets/BOXP-475.md"
  printf '%s\n' '- handover: see https://github.com/boxp/example/pull/701' >>"${vault}/Tickets/BOXP-476.md"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-475|BOXP-475: a]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-476|BOXP-476: b]] #ticket status::in-progress"
  PATH="${bin}:$PATH" CODEX_FAKE_SLEEP=15 CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked' CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-476 >/dev/null &
  for _ in {1..100}; do
    [[ "$(budget_run_count "${state}" BOXP-476)" == 2 ]] && break
    sleep 0.1
  done
  [[ "$(budget_run_count "${state}" BOXP-476)" == 2 ]] || fail "the holder did not start"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked' CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-475 >/dev/null
  kill -0 $! 2>/dev/null || fail "the holder finished before the other ticket was tried"
  [[ "$(budget_run_count "${state}" BOXP-475)" == 2 ]] || fail "a PR URL in Notes must not hold a start"
  assert_file_not_contains "${vault}/Tickets/BOXP-475.md" '開始待ち（'
  wait
}

test_gate_failure_budget_grant_resume_and_no_reset_on_success() {
  local tmp vault state bin out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-463|BOXP-463: grant]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-463 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" a 301 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  budget_fail_tick "${vault}" "${state}" "${bin}" b 301 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-463: grant\]\].*status::blocked'

  # Invalid grants are rejected and change nothing.
  if CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant BOXP-463 --amount 0 --by boxp >/dev/null 2>&1; then
    fail "grant with amount 0 must fail"
  fi
  # PR grants are retained for audit and do not increase the ticket pool.
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant boxp/example#301 --amount 1 --by boxp >/dev/null
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant BOXP-463 --amount 1 --by boxp >/dev/null
  budget_set_lane "${vault}" BOXP-463 grant codex
  # Now one more run is allowed; it passes, and success does not reset counts.
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/301\nTASK_BOARD_RESULT: review' run_tick "${vault}" "${state}" env CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2 >/dev/null
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-463: grant\]\].*status::ready'
  out="$(CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2 bb "${RUNNER}" gate-budget-status BOXP-463)"
  [[ "${out}" == *':used 2, :limit 3'* ]] || fail "success must not reset the budget: ${out}"
  # Granted budget is consumed by the next failure, which blocks again at 3/3.
  budget_set_lane "${vault}" BOXP-463 grant codex
  budget_fail_tick "${vault}" "${state}" "${bin}" d 301 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-463: grant\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-463.md" 'ticket BOXP-463 3/3 \(PR数N=1×2\), PR \(旧上限・監査\) boxp/example#301 3/3'
}

test_gate_failure_budget_stop_completes_after_interrupted_transition() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-465|BOXP-465: interrupted]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-465 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" a 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  budget_fail_tick "${vault}" "${state}" "${bin}" b 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  # The 3rd (last) failure is recorded in the budget, but the Blocked
  # transition fails after the record (runner death / state write failure):
  # the card is restored to its prior lane.
  budget_fail_tick "${vault}" "${state}" "${bin}" c 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3 CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-465: interrupted\]\].*status::in-progress'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" '^assignee: codex$'
  [[ "$(grep -o ':class "ci-failure"' "${state}/gate-failure-budget.edn" | wc -l)" == 3 ]] || fail "3rd failure must be recorded"
  [[ "$(budget_run_count "${state}" BOXP-465)" == 3 ]] || fail "expected exactly 3 runs"

  # The next tick must not start a run; it completes the formal stop instead.
  budget_fail_tick "${vault}" "${state}" "${bin}" d 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  [[ "$(budget_run_count "${state}" BOXP-465)" == 3 ]] || fail "no run may start on the exhausted ticket"
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-465: interrupted\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" 'run=none; transition-id=BOXP-465/gate-budget-stop-'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" 'run を開始せず停止状態へ戻しました'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" 'ticket BOXP-465 3/3 \(PR数N=1×3\)'
  assert_file_contains "${vault}/Tickets/BOXP-465.md" 'gate-budget-grant BOXP-465 --amount N'
  assert_file_not_contains "${vault}/Tickets/BOXP-465.md" 'gate-budget-grant boxp/example#501 --amount N'
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-465.md")" == 1 ]] || fail "exactly one stop note expected"
  if ! ls "${state}"/outbox/pending/BOXP-465-*-blocked.edn >/dev/null 2>&1; then
    fail "the formal stop must record a blocked event"
  fi
  if ls "${state}"/locks/BOXP-465.edn >/dev/null 2>&1; then
    fail "the stop must release the ticket lock"
  fi

  # Blocked + boxp has no automatic action: a further tick changes nothing.
  budget_fail_tick "${vault}" "${state}" "${bin}" e 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  [[ "$(budget_run_count "${state}" BOXP-465)" == 3 ]] || fail "still no run after the stop"
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-465.md")" == 1 ]] || fail "stop note must not repeat"
  # Only a grant for both exhausted scopes reopens one run.
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant BOXP-465 --amount 1 --by boxp >/dev/null
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant boxp/example#501 --amount 1 --by boxp >/dev/null
  budget_set_lane "${vault}" BOXP-465 interrupted codex
  budget_fail_tick "${vault}" "${state}" "${bin}" f 501 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=3
  [[ "$(budget_run_count "${state}" BOXP-465)" == 4 ]] || fail "a grant for both scopes must allow one run"
}

test_gate_failure_budget_stop_reports_when_blocked_card_is_reassigned() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-466|BOXP-466: reassigned]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-466 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" a 601 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  budget_fail_tick "${vault}" "${state}" "${bin}" b 601 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  assert_file_contains "${vault}/Tickets/BOXP-466.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" '^assignee: boxp$'
  [[ "$(budget_run_count "${state}" BOXP-466)" == 2 ]] || fail "expected exactly 2 runs"
  local stops_before
  stops_before="$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-466.md" || true)"
  [[ "${stops_before}" == 0 ]] || fail "no run=none stop expected before the reassignment"

  # The Owner hands the card back to an agent but leaves it in Blocked
  # (candidate :blocked-retry) without a grant: no run may start, and the
  # refusal must not stay silent -- report + assignee boxp, card stays Blocked.
  sed -i "s/^assignee: .*/assignee: codex/" "${vault}/Tickets/BOXP-466.md"
  sed -i 's/\(BOXP-466: reassigned\]\].*\)assignee::boxp/\1assignee::codex/' "${vault}/Boards/Task Board.md"
  budget_fail_tick "${vault}" "${state}" "${bin}" c 601 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  [[ "$(budget_run_count "${state}" BOXP-466)" == 2 ]] || fail "no run may start on the reassigned Blocked card"
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-466: reassigned\]\].*status::blocked'
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-466: reassigned\]\].*assignee::boxp'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" 'run=none; transition-id=BOXP-466/gate-budget-stop-'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" 'action=blocked-retry'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" 'ticket BOXP-466 2/2 \(PR数N=1×2\), PR \(旧上限・監査\) boxp/example#601 2/2'
  assert_file_contains "${vault}/Tickets/BOXP-466.md" 'gate-budget-grant BOXP-466 --amount N'
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-466.md")" == 1 ]] || fail "exactly one stop note expected"
  if ls "${state}"/locks/BOXP-466.edn >/dev/null 2>&1; then
    fail "the stop must release the ticket lock"
  fi
  # Blocked + boxp again: a further tick is silent.
  budget_fail_tick "${vault}" "${state}" "${bin}" d 601 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  [[ "$(budget_run_count "${state}" BOXP-466)" == 2 ]] || fail "still no run after the stop"
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-466.md")" == 1 ]] || fail "stop note must not repeat"
}

test_gate_failure_budget_stop_is_written_once_under_concurrent_ticks() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-468|BOXP-468: race stop]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-468 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" a 801 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  budget_fail_tick "${vault}" "${state}" "${bin}" b 801 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  assert_file_contains "${vault}/Tickets/BOXP-468.md" '^assignee: boxp$'
  sed -i "s/^assignee: .*/assignee: codex/" "${vault}/Tickets/BOXP-468.md"
  sed -i 's/\(BOXP-468: race stop\]\].*\)assignee::boxp/\1assignee::codex/' "${vault}/Boards/Task Board.md"
  # Two ticks both read the reassigned card before either takes the ticket
  # lock (the hold widens that window deterministically); the second must
  # re-read the card under the lock and not write a second stop report.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2 CODEX_TASK_BOARD_TEST_GATE_BUDGET_STOP_HOLD_MILLIS=1500 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-468 >/dev/null &
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2 CODEX_TASK_BOARD_TEST_GATE_BUDGET_STOP_HOLD_MILLIS=1500 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-468 >/dev/null &
  wait
  [[ "$(budget_run_count "${state}" BOXP-468)" == 2 ]] || fail "no run may start on the reassigned Blocked card"
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-468.md")" == 1 ]] || fail "exactly one stop note expected under concurrent ticks"
  assert_file_contains "${vault}/Tickets/BOXP-468.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-468.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-468: race stop\]\].*status::blocked'
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-468: race stop\]\].*assignee::boxp'
  if ls "${state}"/locks/BOXP-468.edn >/dev/null 2>&1; then
    fail "the stop must release the ticket lock"
  fi
}

test_gate_failure_budget_stop_is_serialized_with_grant() {
  local tmp vault state bin i
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-469|BOXP-469: grant race]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-469 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" a 901 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  budget_fail_tick "${vault}" "${state}" "${bin}" b 901 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  assert_file_contains "${vault}/Tickets/BOXP-469.md" '^assignee: boxp$'
  sed -i "s/^assignee: .*/assignee: codex/" "${vault}/Tickets/BOXP-469.md"
  sed -i 's/\(BOXP-469: grant race\]\].*\)assignee::boxp/\1assignee::codex/' "${vault}/Boards/Task Board.md"
  # The stop re-reads the budget, then (test hook) holds the budget lock
  # before the Blocked transition.  An Owner grant issued in that window must
  # wait for the transition instead of landing between the re-read and the
  # Blocked move; otherwise the card would be stopped as "exhausted" while
  # the budget file already shows remaining budget.
  # The hold lasts until the release file is written (30s cap), so the
  # check below does not depend on process start-up time.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2 CODEX_TASK_BOARD_TEST_GATE_BUDGET_STOP_HOLD_AFTER_READ_MILLIS=30000 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-469 >/dev/null &
  local tick_pid=$!
  for i in $(seq 1 300); do
    [[ -f "${state}/test-gate-budget-stop-holding" ]] && break
    sleep 0.1
  done
  [[ -f "${state}/test-gate-budget-stop-holding" ]] || fail "the stop never reached the hold window"
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant BOXP-469 --amount 1 --by boxp >/dev/null &
  local grant_pid=$!
  # Wait until the grant process has opened the budget lock file (it is then
  # inside the lock attempt) or has already finished (zombie / gone).  While
  # the stop still holds the lock, the grant must not have been recorded.
  for i in $(seq 1 300); do
    if ! grep -q 'State:[[:space:]]*[RSD]' "/proc/${grant_pid}/status" 2>/dev/null; then break; fi
    # Matches /proc fd symlink targets, which a glob cannot inspect.
    # shellcheck disable=SC2010
    if grep -q 'gate-failure-budget.lock' < <(ls -l "/proc/${grant_pid}/fd" 2>/dev/null); then break; fi
    sleep 0.1
  done
  sleep 0.5
  assert_file_not_contains "${state}/gate-failure-budget.edn" ':scope :ticket, :key "BOXP-469", :amount 1'
  assert_file_not_contains "${vault}/Tickets/BOXP-469.md" 'gate-budget-stop-'
  : >"${state}/test-gate-budget-stop-release"
  wait "${grant_pid}" || fail "grant must succeed after the stop"
  # The grant returned: the stop must already have completed (the grant was
  # serialized behind the transition), and the card must not still be in the
  # pre-stop state with the grant recorded underneath it.
  assert_file_contains "${vault}/Tickets/BOXP-469.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-469.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-469.md" 'run=none; transition-id=BOXP-469/gate-budget-stop-'
  wait "${tick_pid}"
  [[ "$(budget_run_count "${state}" BOXP-469)" == 2 ]] || fail "no run may start on the reassigned Blocked card"
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-469.md")" == 1 ]] || fail "exactly one stop note expected"
  assert_file_contains "${state}/gate-failure-budget.edn" ':scope :ticket, :key "BOXP-469", :amount 1'
  if ls "${state}"/locks/BOXP-469.edn >/dev/null 2>&1; then
    fail "the stop must release the ticket lock"
  fi
  # A grant that lands before the re-read is honoured: with both scopes
  # granted, the Owner's lane move starts exactly one run and no stop is
  # written.
  CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant boxp/example#901 --amount 1 --by boxp >/dev/null
  budget_set_lane "${vault}" BOXP-469 "grant race" codex
  budget_fail_tick "${vault}" "${state}" "${bin}" c 901 CODEX_TASK_BOARD_GATE_FAILURE_BUDGET=2
  [[ "$(budget_run_count "${state}" BOXP-469)" == 3 ]] || fail "a grant for both scopes must allow one run"
  [[ "$(grep -c 'gate-budget-stop-' "${vault}/Tickets/BOXP-469.md")" == 1 ]] || fail "a granted card must not be stopped again"
}

test_gate_failure_budget_stricter_short_term_limit_still_applies() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-464|BOXP-464: short]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-464 in-progress codex boxp/example
  budget_fail_tick "${vault}" "${state}" "${bin}" same 401 CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=1
  budget_fail_tick "${vault}" "${state}" "${bin}" same 401 CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT=1
  assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-464: short\]\].*status::blocked'
  assert_file_contains "${vault}/Tickets/BOXP-464.md" 'category=pr-gate-retry-limit'
}

test_gate_failure_budget_concurrent_updates_do_not_lose_counts() {
  local tmp state i out
  tmp="$(mktemp -d)"
  state="${tmp}/state"
  # Concurrent processes append grants under the FileLock; none may be lost.
  for i in 1 2 3 4 5 6 7 8; do
    CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-grant BOXP-465 --amount 1 --by boxp >/dev/null &
  done
  wait
  out="$(CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" gate-budget-status BOXP-465)"
  [[ "${out}" == *':used 0'* && "${out}" == *':limit 28'* ]] || fail "concurrent grants lost: ${out}"
}

test_lock_false_deadlock_is_waited_out() {
  bb "${ROOT_DIR}/tests/codex-workspace/task-board-lock-false-deadlock-test.bb"
}

test_shared_lock_false_deadlock_is_waited_out() {
  bb "${ROOT_DIR}/tests/codex-workspace/task-board-shared-lock-false-deadlock-test.bb"
}

test_gate_failure_budget_concurrent_ticks_do_not_lose_counts() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-466|BOXP-466: race a]] #ticket status::in-progress
- [ ] [[Tickets/BOXP-467|BOXP-467: race b]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-466 in-progress codex boxp/example
  write_ticket "${vault}" BOXP-467 in-progress codex boxp/example
  # Both tickets fail on the same PR in separate processes while the budget
  # writer holds the lock; the shared PR must count 2.
  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"x","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/501\nTASK_BOARD_RESULT: review' CODEX_TASK_BOARD_TEST_GATE_BUDGET_HOLD_MILLIS=500 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-466 >"${tmp}/tick-466.log" 2>&1 &
  PATH="${bin}:$PATH" GH_FAKE_CHECKS='[{"name":"y","status":"COMPLETED","conclusion":"FAILURE"}]' CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/501\nTASK_BOARD_RESULT: review' CODEX_TASK_BOARD_TEST_GATE_BUDGET_HOLD_MILLIS=500 CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" tick --ticket BOXP-467 >"${tmp}/tick-467.log" 2>&1 &
  wait
  [[ "$(bb -e '(let [b (read-string (slurp (first *command-line-args*)))] (println (count (filter #(= "boxp/example#501" (:pr %)) (vals (:failures b))))))' "${state}/gate-failure-budget.edn")" == 2 ]] || {
    # A tick that dies says why only on stdout (BOXP-1516).
    tail -n 20 "${tmp}"/tick-*.log >&2
    fail "concurrent gate failures lost a count"
  }
}

test_delegation_gate_end_to_end() {
  local tmp vault state bin mode ticket summary
  for mode in success failed missing; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    mkdir -p "${bin}" "${tmp}/codex-home/sessions"
    make_fake_claude "${bin}"
    cat >"${bin}/codex" <<'FAKE'
#!/usr/bin/env python3
import json, os, pathlib, sys
pathlib.Path(os.environ['TEST_CHILD_ARGS']).write_text(json.dumps(sys.argv))
ident = '11111111-1111-4111-8111-111111111111'
model = sys.argv[sys.argv.index('--model') + 1]
path = pathlib.Path(os.environ['CODEX_HOME']) / 'sessions' / ('rollout-' + ident + '.jsonl')
events = [{'type':'session_meta','payload':{'id':ident}}, {'type':'turn_context','payload':{'model':model}}, {'type':'event_msg','payload':{'type':'task_complete'}}]
path.write_text(''.join(json.dumps(x) + '\n' for x in events))
print(json.dumps({'type':'thread.started','thread_id':ident}))
print(json.dumps({'type':'turn.completed'}))
sys.exit(1 if os.environ['TEST_CHILD_FAILURE'] == 'true' else 0)
FAKE
    chmod +x "${bin}/codex"
    ticket=BOXP-999
    write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: delegation]] #ticket status::in-progress"
    write_ticket "${vault}" "${ticket}" in-progress fable
    PATH="${bin}:$PATH" CODEX_HOME="${tmp}/codex-home" \
      CODEX_TASK_BOARD_BYPASS_APPROVALS=false CLAUDE_FAKE_ARG_LOG="${tmp}/parent-args" TEST_CHILD_ARGS="${tmp}/child-args" \
      TEST_DELEGATION_MODE="$(if [[ "${mode}" == missing ]]; then echo missing; else echo run; fi)" \
      TEST_CHILD_FAILURE="$(if [[ "${mode}" == failed ]]; then echo true; else echo false; fi)" \
      CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >/dev/null
    summary="$(find "${state}/runs/${ticket}" -name summary.edn -print | head -n 1)"
    if [[ "${mode}" == success ]]; then
      assert_file_contains "${summary}" ':status :succeeded'
      assert_file_contains "${tmp}/parent-args" "--add-dir $(dirname "${summary}")"
      python3 - "${tmp}/child-args" "${vault}" <<'CHECK'
import json, sys
args = json.load(open(sys.argv[1]))
assert sys.argv[2] in [args[i + 1] for i, arg in enumerate(args) if arg == '--add-dir']
CHECK
    else
      assert_file_contains "${summary}" ':status :blocked'
      assert_file_contains "${summary}" ':exit-code 1'
      assert_file_not_contains "${vault}/Tickets/${ticket}.md" '^status: done$'
    fi
  done
}

test_optional_delegation_mode_releases_claude_parents() {
  # BOXP-604: optional mode drops the mandatory Codex delegation for Claude
  # parents only. Done needs no delegation evidence; codex-sol stays gated.
  local tmp vault state bin prompt_log summary ticket=BOXP-997
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/prompt"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: optional]] #ticket status::in-progress"
  write_ticket "${vault}" "${ticket}" in-progress claude-opus
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_DELEGATION_MODE=optional CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" \
    CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >/dev/null
  assert_file_contains "${prompt_log}" 'Optional delegation: this run has no mandatory Codex delegation'
  assert_file_contains "${prompt_log}" 'Codex delegation is optional for this run'
  assert_file_not_contains "${prompt_log}" "BOXP-604 trial"
  assert_file_not_contains "${prompt_log}" 'Delegation contract:'
  assert_file_not_contains "${prompt_log}" 'If delegation is unavailable, report blocked'
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^status: done$'
  summary="$(find "${state}/runs/${ticket}" -name summary.edn -print | head -n 1)"
  assert_file_contains "${summary}" ':delegation-mode "optional"'
  if grep -q . < <(find "${state}/runs/${ticket}" -name delegation.json); then
    echo 'optional mode must not create delegation evidence' >&2
    return 1
  fi
}

test_recoverable_delegation_failure_continues() {
  # BOXP-395: a run-local delegation failure stays with the worker, inside the
  # continuation limit. It does not wait for a person and cannot reach done.
  local tmp vault state bin ticket=BOXP-998 prompt_log
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  prompt_log="${tmp}/prompt"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  printf '#!/bin/sh\nexit 1\n' >"${bin}/codex"
  chmod +x "${bin}/codex"
  write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: delegation]] #ticket status::in-progress"
  write_ticket "${vault}" "${ticket}" in-progress fable
  PATH="${bin}:$PATH" CLAUDE_FAKE_PROMPT_LOG="${prompt_log}" TEST_DELEGATION_MODE=run \
    CLAUDE_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >/dev/null
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^assignee: fable$'
  assert_file_contains "${prompt_log}" 'is not a blocker by itself'
  # The failed attempt is not erased.
  assert_file_contains "$(find "${state}/runs/${ticket}" -name delegation.json | head -n 1)" 'failed|"exit": 1'

  # The next run has its own attempt, and done without verified delegation is still refused.
  PATH="${bin}:$PATH" TEST_DELEGATION_MODE=run CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >/dev/null
  assert_file_not_contains "${vault}/Tickets/${ticket}.md" '^status: done$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${ticket}.md" 'category=agent-process-error'
}

test_helper_update_keeps_notes_copy() {
  local tmp vault board copy
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  board="${vault}/Boards/Task Board.md"
  copy='- [ ] [[Tickets/BOXP-993|BOXP-993: test]] #ticket status::in-progress assignee::boxp'
  write_board "${vault}" "${copy}"
  write_ticket "${vault}" BOXP-993 in-progress boxp
  printf '\n## Notes\n%s\nnote about BOXP-993\n' "${copy}" >>"${board}"
  bb "${HELPER}" update BOXP-993 --vault "${vault}" --lane Ready --json >/dev/null
  [[ "$(grep -Fc '[[Tickets/BOXP-993|' "${board}")" == 2 ]] || fail 'expected two BOXP-993 copies'
  grep -Fxq -- "${copy}" < <(sed -n '/^## Notes/,/^## /p' "${board}") || fail 'Notes copy missing'
  assert_file_contains "${board}" '^note about BOXP-993$'
  grep -Fq '[[Tickets/BOXP-993|' < <(sed -n '/^## Ready/,/^## In Progress/p' "${board}") || fail 'Ready card missing'
  if grep -Fq '[[Tickets/BOXP-993|' < <(sed -n '/^## In Progress/,/^## Blocked/p' "${board}"); then
    fail 'In Progress card remains'
  fi
  rm -rf "${tmp}"
}

test_assignment_revisions() {
  local tmp vault state bin rev result code
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-990|BOXP-990: test]] #ticket status::in-progress assignee::boxp'
  write_ticket "${vault}" BOXP-990 review boxp
  result="$(bb "${HELPER}" update BOXP-990 --vault "${vault}" --lane Ready --assignee codex --note 'assignment note' --json)"
  rev="$(printf '%s' "${result}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["rev"])')"
  assert_file_contains "${vault}/Tickets/BOXP-990.md" "^board_rev: ${rev}$"
  assert_file_contains "${vault}/Tickets/BOXP-990.md" 'assignment note'
  assert_file_contains "${vault}/Boards/Task Board.md" "rev::${rev}"
  bb "${HELPER}" show BOXP-990 --vault "${vault}" --json | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["consistency"]["rev-match"] and x["consistency"]["assignee-match"]'
  bb "${HELPER}" verify-dispatch BOXP-990 --vault "${vault}" --expected-rev "${rev}" --assignee codex --json | python3 -c 'import json,sys; assert json.load(sys.stdin)["state"] == "awaiting-pickup"'
  sed -i "s/^board_rev: .*/board_rev: old/; s/^assignee: .*/assignee: boxp/; s/^status: .*/status: review/" "${vault}/Tickets/BOXP-990.md"
  cp "${vault}/Tickets/BOXP-990.md" "${tmp}/before"
  set +e
  bb "${HELPER}" verify-dispatch BOXP-990 --vault "${vault}" --expected-rev "${rev}" --json >"${tmp}/verify"
  code=$?
  set -e
  [[ "$code" == 5 ]] || fail 'expected pending-sync exit 5'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick"
  cmp "${tmp}/before" "${vault}/Tickets/BOXP-990.md" || fail 'mismatch rewrote ticket'
  [[ ! -e "${tmp}/starts" ]] || fail 'mismatch started agent'
  sed -i "s/^board_rev: .*/board_rev: ${rev}/; s/^assignee: .*/assignee: codex/; s/^status: .*/status: ready/" "${vault}/Tickets/BOXP-990.md"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2"
  assert_file_contains "${tmp}/starts" BOXP-990
  assert_file_contains "${vault}/Boards/Task Board.md" 'assignee::boxp'
  bb "${HELPER}" verify-dispatch BOXP-990 --vault "${vault}" --expected-rev "${rev}" --json | python3 -c 'import json,sys; assert json.load(sys.stdin)["state"] == "started"'
  # Duplicate the card: read the line first, then append it.
  local card
  card="$(sed -n '/\[\[Tickets\/BOXP-990|/p' "${vault}/Boards/Task Board.md")"
  printf '%s\n' "${card}" >>"${vault}/Boards/Task Board.md"
  bb "${HELPER}" show BOXP-990 --vault "${vault}" --json | python3 -c 'import json,sys; assert json.load(sys.stdin)["consistency"]["duplicate-cards"] == 2'
}

test_assignment_superseded() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-991|BOXP-991: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-991 in-progress codex
  # A superseded run's done is discarded, so it must not reset the continuation budget.
  mkdir -p "${state}"
  printf '{"BOXP-991" {:count 3}}\n' >"${state}/continuation-budget.edn"
  bb "${HELPER}" update BOXP-991 --vault "${vault}" --lane Ready --assignee codex >/dev/null
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  local pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/starts" ]] || fail 'agent did not start'
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-991 --vault "${vault}" --required --text late --source test >/dev/null
  bb "${HELPER}" update BOXP-991 --vault "${vault}" --lane Ready --assignee boxp --note 'new assignment' >/dev/null
  wait "${pid}"
  assert_file_contains "${vault}/Tickets/BOXP-991.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/BOXP-991.md" 'newer assignment \(board_rev'
  assert_file_contains "${vault}/Boards/Task Board.md" 'status::ready.*assignee::boxp'
  assert_run_summary_contains "${state}" BOXP-991 ':superseded-by'
  assert_file_not_contains "${vault}/Tickets/BOXP-991.md" 'runの結果を保留'
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-991'
}

test_assignment_repairs() {
  local tmp vault state bin old new rev1 rev2
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  old="rs-0000"
  new="pnhdlqrk-0000"
  # A newer ticket is a complete helper write whose card update was lost: the card is repaired and dispatched.
  write_board "${vault}" "- [ ] [[Tickets/BOXP-992|BOXP-992: test]] #ticket status::in-progress assignee::boxp rev::${old}"
  write_ticket "${vault}" BOXP-992 ready codex
  sed -i "s/^type: task$/type: task\nboard_rev: ${new}/" "${vault}/Tickets/BOXP-992.md"
  cp "${vault}/Boards/Task Board.md" "${tmp}/board-before"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick0" 2>&1
  cmp "${tmp}/board-before" "${vault}/Boards/Task Board.md" || fail 'card repaired inside the warn window'
  [[ ! -e "${tmp}/starts" ]] || fail 'stale card dispatched inside the warn window'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS=0 >"${tmp}/tick" 2>&1
  assert_file_contains "${tmp}/tick" 'the card write was lost, repairing the card from ticket rev=.* for BOXP-992|BOXP-992; the card write was lost'
  assert_file_contains "${tmp}/starts" BOXP-992
  # The dispatched run's terminal transition issues a fresh revision on both
  # the card and the ticket, so the repaired stale revision is gone.
  rev1="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/BOXP-992.md")"
  [[ -n "${rev1}" && "${rev1}" != "${old}" ]] || fail "stale ticket revision after repair: ${rev1}"
  assert_file_contains "${vault}/Boards/Task Board.md" "BOXP-992.*rev::${rev1}"
  assert_file_not_contains "${vault}/Boards/Task Board.md" "BOXP-992.*rev::${old}"
  # A newer card whose ticket never arrives: after the warn window the ticket frontmatter is repaired from the card.
  rm -rf "${vault}" "${state}" "${tmp}/starts"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-993|BOXP-993: test]] #ticket status::in-progress assignee::codex rev::${new}"
  write_ticket "${vault}" BOXP-993 review boxp
  sed -i "s/^type: task$/type: task\nboard_rev: ${old}/" "${vault}/Tickets/BOXP-993.md"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS=0 >"${tmp}/tick" 2>&1
  assert_file_contains "${tmp}/tick" 'WARN: assignment revision mismatch persisted for BOXP-993'
  # The repaired ticket carries the card's assignee, so the same tick dispatches it.
  assert_file_contains "${tmp}/tick" 'processing BOXP-993 from In Progress'
  assert_file_contains "${tmp}/starts" BOXP-993
  # The dispatched run's terminal transition then issues a fresh revision to both.
  rev1="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/BOXP-993.md")"
  [[ -n "${rev1}" && "${rev1}" != "${old}" ]] || fail "stale ticket revision after repair: ${rev1}"
  assert_file_contains "${vault}/Boards/Task Board.md" "BOXP-993.*rev::${rev1}"
  # Notes and text edits keep the revision; only a lane or assignee change issues a new one.
  rm -rf "${vault}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-994|BOXP-994: test]] #ticket status::in-progress assignee::boxp'
  write_ticket "${vault}" BOXP-994 in-progress boxp
  rev1="$(bb "${HELPER}" update BOXP-994 --vault "${vault}" --lane Ready --assignee codex --json | python3 -c 'import json,sys; print(json.load(sys.stdin)["rev"])')"
  rev2="$(bb "${HELPER}" update BOXP-994 --vault "${vault}" --note 'progress only' --json | python3 -c 'import json,sys; print(json.load(sys.stdin)["rev"])')"
  [[ -n "${rev1}" && "${rev1}" == "${rev2}" ]] || fail "note-only update changed revision ${rev1} -> ${rev2}"
  assert_file_contains "${vault}/Boards/Task Board.md" "rev::${rev1}"
}

test_dynamic_todo_midrun() {
  local tmp vault state bin pid rev board_rev
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-990|BOXP-990: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-990 in-progress codex
  bb "${HELPER}" update BOXP-990 --vault "${vault}" --lane Ready --assignee codex >/dev/null
  board_rev="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/BOXP-990.md")"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_FAKE_ARG_LINES="${tmp}/args" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/starts" ]] || fail 'agent did not start'
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-990 --vault "${vault}" --required --text task --source test >/dev/null
  wait "${pid}"
  assert_file_contains "${vault}/Tickets/BOXP-990.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-990.md" '^assignee: codex$'
  assert_file_contains "${vault}/Tickets/BOXP-990.md" 'runの結果を保留'
  [[ "${board_rev}" == "$(sed -n 's/^board_rev: //p' "${vault}/Tickets/BOXP-990.md")" ]] || fail 'todo_state changed board_rev'
  assert_file_not_contains "${tmp}/tick" 'newer assignment'
  assert_file_not_contains "${tmp}/args" '^--dangerously-bypass-hook-trust$'
  assert_run_summary_contains "${state}" BOXP-990 ':gate "held"'
  assert_run_summary_contains "${state}" BOXP-990 ':result "continue"'
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_TODO_VAULT="${vault}" CODEX_FAKE_TODO_MODULE="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" run_tick "${vault}" "${state}" env >"${tmp}/tick2"
  assert_file_contains "${tmp}/prompt" "read back merges and external operations"
  assert_file_contains "${tmp}/prompt" "TD-01【必須】task"
  assert_file_contains "${vault}/Tickets/BOXP-990.md" '^status: done$'
}

# Mock paths: agents and vaults below are isolated temporary fixtures.
test_todo_optional_and_legacy() {
  local tmp vault state bin pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-980|BOXP-980: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-980 in-progress codex
  # Establish a received body before the optional-only mid-run addition.
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-980 --vault "${vault}" --optional --text baseline --source test >/dev/null
  local rev
  rev="$(bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" status BOXP-980 --vault "${vault}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" ack BOXP-980 --vault "${vault}" --rev "${rev}" >/dev/null
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-980 --vault "${vault}" --optional --text optional --source test >/dev/null
  wait "${pid}"
  assert_file_contains "${vault}/Tickets/BOXP-980.md" '^status: done$'
  assert_file_contains "${vault}/Tickets/BOXP-980.md" 'todo_state: .*unreceived=1 open=1'
  rm -rf "${vault}" "${state}" "${tmp}/starts"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-981|BOXP-981: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-981 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/legacy" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  sed -i '/^## Summary$/a changed legacy body' "${vault}/Tickets/BOXP-981.md"
  wait "${pid}"
  assert_file_contains "${vault}/Tickets/BOXP-981.md" '^status: ready$'
  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >"${tmp}/legacy2"
  assert_file_contains "${vault}/Tickets/BOXP-981.md" '^status: done$'
}

test_todo_post_move_recheck() {
  local tmp vault state bin pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-982|BOXP-982: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-982 in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_TODO_RECHECK_DIR="${tmp}" run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 300); do
    [[ -e "${tmp}/moved" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/moved" ]] || fail 'post-move rendezvous missing'
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-982 --vault "${vault}" --required --text late --source test >/dev/null
  touch "${tmp}/continue"
  wait "${pid}"
  if [[ "${CODEX_TASK_BOARD_CONTINUATION_LIMIT:-8}" == 0 ]]; then
    assert_file_contains "${vault}/Tickets/BOXP-982.md" '^status: blocked$'
    assert_file_contains "${vault}/Tickets/BOXP-982.md" 'todo-gate-exhausted'
    assert_file_contains "${vault}/Tickets/BOXP-982.md" 'finished with result blocked'
  else
    assert_file_contains "${vault}/Tickets/BOXP-982.md" '^status: ready$'
    assert_file_contains "${vault}/Tickets/BOXP-982.md" 'finished with result ready'
  fi
  assert_file_not_contains "${vault}/Tickets/BOXP-982.md" 'finished with result done'
  assert_run_summary_contains "${state}" BOXP-982 ':gate "held"'
  assert_run_summary_contains "${state}" BOXP-982 ':result "continue"'
  local ledger
  ledger="$(find "${state}/ai-ops/ledger" -name 'events-*.jsonl' | head -n 1)"
  if [[ "${CODEX_TASK_BOARD_CONTINUATION_LIMIT:-8}" == 0 ]]; then
    assert_run_summary_contains "${state}" BOXP-982 ':blocker-category "todo-gate-exhausted"'
    assert_file_contains "${ledger}" '"lane_to":"blocked"'
    assert_file_contains "${ledger}" '"status":"blocked"'
  else
    assert_file_contains "${ledger}" '"lane_to":"ready"'
    assert_file_not_contains "${ledger}" '"lane_to":"done"'
    [[ ! -d "${state}/outbox/pending" ]] || ! grep -q . < <(find "${state}/outbox/pending" -type f) || fail 'held run emitted a Task Board wake event'
  fi
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-982'
}

test_todo_post_move_recheck_exhausted() {
  CODEX_TASK_BOARD_CONTINUATION_LIMIT=0 test_todo_post_move_recheck
}

test_todo_blocked_post_move_recheck() {
  local tmp vault state bin pid limit="${CODEX_TASK_BOARD_CONTINUATION_LIMIT:-8}"
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-986|BOXP-986: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-986 in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_LIMIT="${limit}" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' CODEX_TASK_BOARD_TEST_TODO_RECHECK_DIR="${tmp}" run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 300); do
    [[ -e "${tmp}/moved" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/moved" ]] || fail 'blocked post-move rendezvous missing'
  assert_file_contains "${vault}/Tickets/BOXP-986.md" '^status: blocked$'
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-986 --vault "${vault}" --required --text late --source test >/dev/null
  touch "${tmp}/continue"
  wait "${pid}"
  assert_run_summary_contains "${state}" BOXP-986 ':gate "held"'
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-986'
  local ledger
  ledger="$(find "${state}/ai-ops/ledger" -name 'events-*.jsonl' | head -n 1)"
  if [[ "${limit}" == 0 ]]; then
    assert_file_contains "${vault}/Tickets/BOXP-986.md" '^status: blocked$'
    assert_file_contains "${vault}/Tickets/BOXP-986.md" '継続予算切れのためBlockedのまま。未受領: .*TD-01'
    assert_run_summary_contains "${state}" BOXP-986 ':status :blocked'
    assert_file_contains "${ledger}" '"lane_to":"blocked"'
  else
    assert_file_contains "${vault}/Tickets/BOXP-986.md" '^status: ready$'
    assert_file_contains "${vault}/Tickets/BOXP-986.md" '^assignee: codex$'
    assert_file_contains "${vault}/Boards/Task Board.md" 'BOXP-986'
    assert_file_contains "${vault}/Tickets/BOXP-986.md" 'Blockedを保留して担当の次runへ継続: .*TD-01'
    assert_run_summary_contains "${state}" BOXP-986 ':result "continue"'
    assert_file_not_contains "$(find "${state}/runs/BOXP-986" -name summary.edn | sort | tail -n 1)" ':blocker-category'
    assert_file_contains "${ledger}" '"lane_to":"ready"'
    assert_file_not_contains "${ledger}" '"lane_to":"blocked"'
  fi
  # An optional addition leaves the Blocked result alone.
  local vault2="${tmp}/vault2" state2="${tmp}/state2"
  rm -f "${tmp}/moved" "${tmp}/continue"
  write_board "${vault2}" '- [ ] [[Tickets/BOXP-987|BOXP-987: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault2}" BOXP-987 in-progress codex
  local todo_module="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" rev
  bb "${todo_module}" add BOXP-987 --vault "${vault2}" --required --text work --source test >/dev/null
  rev="$(bb "${todo_module}" status BOXP-987 --vault "${vault2}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  bb "${todo_module}" ack BOXP-987 --vault "${vault2}" --rev "${rev}" >/dev/null
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: blocked' CODEX_TASK_BOARD_TEST_TODO_RECHECK_DIR="${tmp}" run_tick "${vault2}" "${state2}" env >"${tmp}/tick2" &
  pid=$!
  for _ in $(seq 1 300); do
    [[ -e "${tmp}/moved" ]] && break
    sleep 0.1
  done
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-987 --vault "${vault2}" --optional --text later --source test >/dev/null
  touch "${tmp}/continue"
  wait "${pid}"
  assert_file_contains "${vault2}/Tickets/BOXP-987.md" '^status: blocked$'
  assert_file_not_contains "${vault2}/Tickets/BOXP-987.md" '判定直後の追加'
}

test_todo_blocked_post_move_recheck_exhausted() {
  CODEX_TASK_BOARD_CONTINUATION_LIMIT=0 test_todo_blocked_post_move_recheck
}

test_todo_plan_protection() {
  local tmp vault
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-983|BOXP-983: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-983 in-progress codex
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-983 --vault "${vault}" --required --text protected --source test >/dev/null
  if bb "${HELPER}" update BOXP-983 --vault "${vault}" --plan 'other' >"${tmp}/out" 2>"${tmp}/err"; then fail 'plan protection did not reject'; fi
  assert_file_contains "${tmp}/err" 'changes existing TD items'
  bb "${HELPER}" update BOXP-983 --vault "${vault}" --plan 'other' --force-plan >"${tmp}/out"
  assert_file_not_contains "${vault}/Tickets/BOXP-983.md" 'TD-01'
}

test_todo_budget_exhausted() {
  local tmp vault state bin pid
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-984|BOXP-984: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-984 in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_CONTINUATION_LIMIT=0 CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-984 --vault "${vault}" --required --text task --source test >/dev/null
  wait "${pid}"
  assert_file_contains "${vault}/Tickets/BOXP-984.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-984.md" 'todo-gate-exhausted'
  assert_run_summary_contains "${state}" BOXP-984 ':gate "held"'
  assert_run_summary_contains "${state}" BOXP-984 ':result "continue"'
}

test_todo_hook_arguments() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault with 'quote"
  state="${tmp}/state with \"quote"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-985|BOXP-985: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-985 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_ARG_LINES="${tmp}/args" run_tick "${vault}" "${state}" env >"${tmp}/tick"
  assert_file_contains "${tmp}/args" '^--dangerously-bypass-hook-trust$'
  bb -e '
    (require (quote [clojure.string :as str]))
    (let [lines (filter #(str/starts-with? % "hooks.") (str/split-lines (slurp (first *command-line-args*))))
          ;; TOML basic strings allow only these escapes and exclude control characters.
          basic "\\\"(?:[^\\\"\\\\\\x00-\\x1f]|\\\\(?:[\\\"\\\\bfnrt]|u[0-9a-fA-F]{4}|U[0-9a-fA-F]{8}))*\\\""
          pattern (re-pattern (str "hooks\\.(PostToolUse|PreToolUse|Stop)=\\[\\{matcher=" basic ",hooks=\\[\\{type=\\\"command\\\",command=" basic "\\}\\]\\}\\]"))]
      (when-not (and (= 3 (count lines)) (every? #(re-matches pattern %) lines))
        (binding [*out* *err*] (println "invalid hook TOML"))
        (System/exit 1)))' "${tmp}/args"
}

test_todo_concurrent_writers() {
  local tmp vault state bin pid rev todo plan
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  todo="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-986|BOXP-986: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-986 in-progress codex
  bb "${todo}" add BOXP-986 --vault "${vault}" --id TD-01 --required --text first --source test >/dev/null
  rev="$(bb "${todo}" status BOXP-986 --vault "${vault}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  # Race helper writes with the runner's frontmatter and Notes writes. A stale
  # ack is an expected CAS failure and is retried after all changes settle.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  plan=$'- [x] TD-01【必須】first\n  - 由来: test'
  bb "${HELPER}" update BOXP-986 --vault "${vault}" --plan "$plan" >"${tmp}/checkbox" 2>&1 &
  local c=$!
  bb "${todo}" add BOXP-986 --vault "${vault}" --id TD-02 --optional --text second --source test >"${tmp}/add" &
  local a=$!
  bb "${HELPER}" append-note BOXP-986 --vault "${vault}" --source test --note 'parallel note' >"${tmp}/note" &
  local n=$!
  bb "${todo}" ack BOXP-986 --vault "${vault}" --rev "${rev}" >"${tmp}/ack" 2>&1 &
  local k=$!
  wait "$a"
  wait "$n"
  wait "$k" || true
  # If the add won, the plan guard correctly rejects the stale plan.
  wait "$c" || true
  wait "$pid"
  rev="$(bb "${todo}" status BOXP-986 --vault "${vault}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  bb "${todo}" ack BOXP-986 --vault "${vault}" --rev "$rev" >/dev/null
  # update --plan serializes checkbox edits with the same file lock.
  plan=$'- [x] TD-01【必須】first\n  - 由来: test\n- [ ] TD-02【任意】second\n  - 由来: test'
  bb "${HELPER}" update BOXP-986 --vault "${vault}" --plan "$plan" >/dev/null
  assert_file_contains "${vault}/Tickets/BOXP-986.md" 'parallel note'
  assert_file_contains "${vault}/Tickets/BOXP-986.md" '\[x\] TD-01【必須】first'
  assert_file_contains "${vault}/Tickets/BOXP-986.md" 'TD-02【任意】second'
  assert_file_contains "${vault}/Tickets/BOXP-986.md" '^todo_ack_rev:'
  assert_file_contains "${vault}/Tickets/BOXP-986.md" 'runの結果を保留'
}

test_todo_restart_delivery() {
  local tmp vault state bin old_run todo before rev
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  old_run="20260710T000000Z"
  todo="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
  mkdir -p "${bin}" "${state}/locks" "${state}/runs/BOXP-987/${old_run}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-987|BOXP-987: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-987 in-progress codex
  bb "${todo}" add BOXP-987 --vault "${vault}" --required --text restart-work --source test >/dev/null
  before="$(cat "${vault}/Tickets/BOXP-987.md")"
  bb "${todo}" add BOXP-987 --vault "${vault}" --required --text restart-work --source test >/dev/null
  [[ "${before}" == "$(cat "${vault}/Tickets/BOXP-987.md")" ]] || fail 'duplicate add changed ticket'
  printf '%s\n' '{:ticket "BOXP-987" :run-id "20260710T000000Z" :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old-instance" :heartbeat-at "2000-01-01T00:00:00Z"}' >"${state}/locks/BOXP-987.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_TODO_VAULT="${vault}" CODEX_FAKE_TODO_MODULE="${todo}" run_tick "${vault}" "${state}" env >"${tmp}/tick"
  assert_file_contains "${state}/runs/BOXP-987/${old_run}/summary.edn" ':status :interrupted'
  assert_file_contains "${tmp}/prompt" 'TD-01【必須】restart-work'
  assert_file_contains "${vault}/Tickets/BOXP-987.md" '^status: done$'
  rev="$(bb "${todo}" status BOXP-987 --vault "${vault}" --json | bb -e '(require (quote cheshire.core)) (println (:rev (cheshire.core/parse-string (slurp *in*) true)))')"
  before="$(cat "${vault}/Tickets/BOXP-987.md")"
  bb "${todo}" ack BOXP-987 --vault "${vault}" --rev "${rev}" >/dev/null
  [[ "${before}" == "$(cat "${vault}/Tickets/BOXP-987.md")" ]] || fail 'duplicate ack changed ticket'
}

test_todo_preserves_existing_outcomes() {
  local tmp vault state bin pid mode
  for mode in continue nonzero; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    write_board "${vault}" '- [ ] [[Tickets/BOXP-988|BOXP-988: test]] #ticket status::in-progress assignee::codex'
    write_ticket "${vault}" BOXP-988 in-progress codex
    local result=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' exitcode=0
    if [[ "$mode" == nonzero ]]; then
      result='TASK_BOARD_RESULT: done'
      exitcode=2
    fi
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 CODEX_FAKE_EXIT="${exitcode}" CODEX_FAKE_MESSAGE="${result}" run_tick "${vault}" "${state}" env >"${tmp}/tick" &
    pid=$!
    for _ in $(seq 1 100); do
      [[ -e "${tmp}/starts" ]] && break
      sleep 0.1
    done
    bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" add BOXP-988 --vault "${vault}" --required --text later --source test >/dev/null
    wait "${pid}"
    if [[ "$mode" == nonzero ]]; then
      assert_file_contains "${vault}/Tickets/BOXP-988.md" '^status: blocked$'
    else
      assert_file_contains "${vault}/Tickets/BOXP-988.md" '^status: ready$'
    fi
    assert_file_not_contains "${vault}/Tickets/BOXP-988.md" 'runの結果を保留'
  done
}

test_todo_existing_holds_win() {
  local tmp vault state bin pid mode todo
  todo="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
  for mode in review idle; do
    tmp="$(mktemp -d)"
    vault="${tmp}/vault"
    state="${tmp}/state"
    bin="${tmp}/bin"
    mkdir -p "${bin}"
    make_fake_codex "${bin}"
    make_fake_claude "${bin}"
    if [[ "$mode" == review ]]; then
      write_board "${vault}" '- [ ] [[Tickets/BOXP-989|BOXP-989: test]] #ticket status::in-progress assignee::codex'
      write_ticket "${vault}" BOXP-989 in-progress codex
      PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick" &
      pid=$!
    else
      write_board "${vault}" '- [ ] [[Tickets/BOXP-989|BOXP-989: test]] #ticket status::in-progress assignee::fable'
      write_ticket "${vault}" BOXP-989 in-progress fable
      PATH="${bin}:$PATH" CLAUDE_FAKE_START_LOG="${tmp}/starts" CLAUDE_FAKE_SLEEP=8 CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS=2 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
      pid=$!
    fi
    for _ in $(seq 1 100); do
      [[ -e "${tmp}/starts" ]] && break
      sleep 0.1
    done
    [[ -e "${tmp}/starts" ]] || fail 'mock agent did not start'
    bb "${todo}" add BOXP-989 --vault "${vault}" --required --text pending --source test >/dev/null
    wait "${pid}"
    assert_file_contains "${vault}/Tickets/BOXP-989.md" '^status: in-progress$'
    assert_file_not_contains "${vault}/Tickets/BOXP-989.md" 'runの結果を保留'
    if [[ "$mode" == review ]]; then
      assert_file_contains "${vault}/Tickets/BOXP-989.md" 'Review gate failed'
    else
      assert_run_summary_contains "${state}" BOXP-989 ':idle-timeout\? true'
    fi
  done
}

test_terminal_revision_lww_and_duplicates() {
  local tmp vault state bin mode rev before variant
  # norev: a legacy card without rev:: before the terminal stamp must not be
  # projected back either when the old Board copy is restored.
  for variant in rev norev; do
    for mode in blocked "done"; do
      tmp="$(mktemp -d)"
      vault="${tmp}/vault"
      state="${tmp}/state"
      bin="${tmp}/bin"
      mkdir -p "${bin}"
      make_fake_codex "${bin}"
      if [[ "${variant}" == rev ]]; then
        write_board "${vault}" '- [ ] [[Tickets/BOXP-991|BOXP-991: test]] #ticket status::in-progress assignee::codex rev::old'
        write_ticket "${vault}" BOXP-991 in-progress codex
        sed -i '/^status:/a board_rev: old' "${vault}/Tickets/BOXP-991.md"
      else
        write_board "${vault}" '- [ ] [[Tickets/BOXP-991|BOXP-991: test]] #ticket status::in-progress assignee::codex'
        write_ticket "${vault}" BOXP-991 in-progress codex
      fi
      cp "${vault}/Boards/Task Board.md" "${tmp}/old"
      PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE="TASK_BOARD_RESULT: ${mode}" run_tick "${vault}" "${state}" env >"${tmp}/run"
      assert_file_contains "${vault}/Tickets/BOXP-991.md" "^status: ${mode}$"
      rev="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/BOXP-991.md")"
      [[ "$rev" != old && "$rev" =~ ^[a-z0-9]+-[0-9a-f]{4}$ ]] || fail 'missing fresh revision'
      assert_file_contains "${vault}/Boards/Task Board.md" "rev::${rev}"
      assert_run_summary_contains "${state}" BOXP-991 ':status :(blocked|succeeded)'
      cp "${tmp}/old" "${vault}/Boards/Task Board.md"
      for _ in 1 2 3; do PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/held-starts" CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS=0 run_tick "${vault}" "${state}" env >>"${tmp}/sync"; done
      assert_file_contains "${vault}/Tickets/BOXP-991.md" "^status: ${mode}$"
      [[ ! -e "${tmp}/held-starts" ]] || fail 'restored card dispatched'
      if [[ "${variant}" == rev ]]; then
        assert_file_contains "${vault}/Boards/Task Board.md" "status::${mode}.*rev::${rev}"
      else
        # The pre-transition rev-less line is indistinguishable from a user who
        # rebuilt it by hand: it is held (no projection / dispatch) but never
        # rewritten, so a hand-made re-request is not reverted to ${mode}.
        cmp -s "${tmp}/old" "${vault}/Boards/Task Board.md" || fail 'held rev-less card was rewritten'
        assert_file_contains "${tmp}/sync" "WARN: BOXP-991 card equals the pre-transition rev-less line"
        # A re-request moves the same rev-less line to another lane (here Ready,
        # e.g. edited on a replica that still showed the old Board). It differs
        # from the pre-transition Board and must be followed, not reverted.
        sed -n '/BOXP-991/p' "${tmp}/old" >"${tmp}/line"
        write_board "${vault}" ''
        sed -i "/^## Ready/r ${tmp}/line" "${vault}/Boards/Task Board.md"
        for _ in 1 2; do PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: continue' CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS=0 run_tick "${vault}" "${state}" env >"${tmp}/rerequest"; done
        assert_file_not_contains "${vault}/Tickets/BOXP-991.md" "^status: ${mode}$"
        assert_file_not_contains "${vault}/Boards/Task Board.md" "BOXP-991.*status::${mode}"
      fi
    done
  done
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-990|BOXP-990: test]] #ticket status::in-progress assignee::codex rev::old'
  write_ticket "${vault}" BOXP-990 in-progress codex
  sed -i '/^status:/a board_rev: old' "${vault}/Tickets/BOXP-990.md"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_POST_COMMIT_EXCEPTION=true CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/exception"
  assert_run_summary_contains "${state}" BOXP-990 ':status :blocked'
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-992|BOXP-992: test]] #ticket status::in-progress assignee::codex rev::old'
  sed -i '/^## Done/a\\n- [x] [[Tickets/BOXP-992|BOXP-992: test]] #ticket status::done assignee::boxp rev::old done::2026-01-01' "${vault}/Boards/Task Board.md"
  write_ticket "${vault}" BOXP-992 in-progress codex
  before="$(sha256sum "${vault}/Tickets/BOXP-992.md") $(stat -c %Y "${vault}/Tickets/BOXP-992.md")"
  for _ in 1 2; do PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/duplicate"; done
  [[ "$before" == "$(sha256sum "${vault}/Tickets/BOXP-992.md") $(stat -c %Y "${vault}/Tickets/BOXP-992.md")" && ! -e "${tmp}/starts" ]] || fail 'duplicate projected or dispatched'
  if CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" TEST_RUNNER="${RUNNER}" bb -e '(System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER")) (move-card! "BOXP-992" "done")' >"${tmp}/move" 2>&1; then
    fail 'duplicate move succeeded'
  fi
  assert_file_contains "${tmp}/move" 'duplicate board cards for BOXP-992'
}

# BOXP-847 (spec: task-board-assignment-integrity D1-D3): a duplicate card that
# appears while the agent runs (Obsidian Sync merge) makes the terminal
# transition fail. The runner must not exit, must record the returned result
# as transition-pending and must not dispatch the ticket again from In Progress.
test_duplicate_at_terminal_transition_is_not_rerun() {
  local tmp vault state bin board pid rc starts
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  board="${vault}/Boards/Task Board.md"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" ''
  sed -i '/^## Ready/a - [ ] [[Tickets/BOXP-993|BOXP-993: test]] #ticket status::ready assignee::codex rev::r1' "${board}"
  write_ticket "${vault}" BOXP-993 ready codex
  sed -i '/^status:/a board_rev: r1' "${vault}/Tickets/BOXP-993.md"
  PATH="${bin}:$PATH" CODEX_FAKE_SLEEP=4 CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/starts" ]] || fail 'agent did not start'
  # the merge keeps the pre-move Ready line next to the moved In Progress line
  sed -i '/^## Ready/a - [ ] [[Tickets/BOXP-993|BOXP-993: test]] #ticket status::ready assignee::codex rev::r1' "${board}"
  rc=0
  wait "${pid}" || rc=$?
  [[ "${rc}" == 0 ]] || {
    cat "${tmp}/tick1" >&2
    fail "runner exited with ${rc} on a duplicate card"
  }
  assert_run_summary_contains "${state}" BOXP-993 ':status :transition-pending'
  assert_run_summary_contains "${state}" BOXP-993 ':result "done"'
  assert_file_contains "${vault}/Tickets/BOXP-993.md" '結果未適用: run '
  [[ "$(grep -c 'Tickets/BOXP-993|' "${board}")" == 2 ]] || fail 'cards were rewritten'
  # still duplicated, then cleaned up by hand to one In Progress card: never re-run
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  sed -i '/^## Ready/,/^## In Progress/{/Tickets\/BOXP-993|/d}' "${board}"
  [[ "$(grep -c 'Tickets/BOXP-993|' "${board}")" == 1 ]] || fail 'expected one In Progress card'
  for _ in 1 2; do PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1; done
  starts="$(wc -l <"${tmp}/starts")"
  [[ "${starts}" == 1 ]] || fail "re-dispatched from In Progress (${starts} starts)"
  [[ "$(grep -c "結果返却済みの保留" "${vault}/Tickets/BOXP-993.md")" == 1 ]] || {
    cat "${tmp}/tick3" "${vault}/Tickets/BOXP-993.md" "${board}" >&2
    fail "expected one held note"
  }
}

test_workspace_reuse() {
  local tmp source state bin old new known
  tmp="$(mktemp -d)"
  source="$tmp/source"
  state="$tmp/state"
  bin="$tmp/bin"
  known="$tmp/known"
  mkdir -p "$bin" "$state/locks" "$tmp/proc/100"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  make_fake_gh "$bin"
  make_prune_source_repo "$source"
  git -C "$source" rev-parse HEAD >"$known"
  old="$(add_prune_run "$state" "$source" BOXP-999 20200101T000000Z)"
  echo 'node_modules/' >>"$(git -C "$old" rev-parse --git-path info/exclude)"
  mkdir -p "$old/node_modules"
  echo keep >"$old/node_modules/data"
  local inode
  inode="$(stat -c %i "$old/node_modules/data")"
  echo note >"$state/workspaces/BOXP-999/20200101T000000Z/note.txt"
  printf '{:run-id "20200102T000000Z"}\n' >"$state/locks/BOXP-999.edn"
  new="$state/workspaces/BOXP-999/20200102T000000Z/ghq/github.com/boxp/example"
  PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" CODEX_TASK_BOARD_ROOT="$state" CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" TEST_RUNNER="$RUNNER" TEST_SOURCE="$source" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
    (alter-var-root (var ticket-repos) (constantly (fn [_] ["boxp/example"])))
    (let [r (first (:repo-worktrees (prepare-run-workspace! "BOXP-999" "20200102T000000Z")))]
      (assert (= "20200101T000000Z" (:reused-from r))))'
  assert_file_contains "$state/runs/BOXP-999/20200102T000000Z/workspace-reuse.edn" ":reused-from \"20200101T000000Z\""
  [[ ! -e "$old" && "$(stat -c %i "$new/node_modules/data")" == "$inode" ]] || fail 'worktree was not moved'
  [[ "$(git -C "$new" rev-parse HEAD)" == "$(git -C "$source" rev-parse HEAD)" ]] || fail 'wrong HEAD'
  [[ "$(git -C "$new" branch --show-current)" == codex-task-board/BOXP-999-20200102T000000Z ]] || fail 'wrong branch'
  [[ -f "$state/workspaces/BOXP-999/20200101T000000Z/note.txt" ]] || fail 'old note lost'
  ! git -C "$source" show-ref --verify --quiet refs/heads/codex-task-board/BOXP-999-20200101T000000Z || fail 'old branch retained'
  printf '{:run-id "20200103T000000Z"}\n' >"$state/locks/BOXP-999.edn"
  PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" CODEX_TASK_BOARD_ROOT="$state" CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" TEST_RUNNER="$RUNNER" TEST_SOURCE="$source" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
    (let [r (prepare-repo-worktree! (run-workspace-dir "BOXP-999" "20200103T000000Z") "BOXP-999" "20200103T000000Z" "boxp/example")]
      (assert (= "20200102T000000Z" (:reused-from r)))
      (assert (nil? (:hold (inspect-checkout (fs/real-path (run-workspace-dir "BOXP-999" "20200103T000000Z")) (:path r) (atom {}))))))'
  local third="$state/workspaces/BOXP-999/20200103T000000Z/ghq/github.com/boxp/example"
  [[ "$(stat -c %i "$third/node_modules/data")" == "$inode" ]] || fail 'chain copied ignored output'
  [[ "$(git -C "$third" reflog show HEAD | wc -l)" -le 1 ]] || fail 'reflog grew across reuse'
}

# BOXP-1139 (spec codex-workspace-cleanup §7): ticket-dedicated worktrees under
# the ghq root are created only when needed, registered at the end of the run
# that made them, offered to the ticket's next run and reclaimed after Done.
ghq_case_runner() {
  # Loads the runner with the fixture ghq root and evaluates $1.
  TEST_RUNNER="${RUNNER}" bb -e "
    (System/setProperty \"babashka.file\" \"/tmp/load-runner.bb\")
    (load-file (System/getenv \"TEST_RUNNER\"))
    $1"
}

test_ghq_ticket_worktree() {
  local tmp vault state bin ghq source known out wt foreign other ws run1 run2
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  ghq="${tmp}/ghq"
  source="${ghq}/github.com/boxp/example"
  known="${tmp}/known"
  out="${tmp}/out"
  ws="${state}/workspaces"
  run1=20200102T000000Z
  run2=20200103T000000Z
  mkdir -p "${bin}" "${state}/locks" "${tmp}/proc/100" "${ghq}/github.com/boxp"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  git -C "${source}" symbolic-ref refs/remotes/origin/HEAD refs/remotes/origin/main
  git -C "${source}" rev-parse HEAD >"${known}"
  write_board "${vault}" ""
  write_ticket "${vault}" BOXP-1201 in-progress claude-opus boxp/example
  write_ticket "${vault}" BOXP-1202 in-progress claude-opus boxp/example
  wt="${ghq}/github.com/boxp/example=codex-task-board-BOXP-1201"
  foreign="${ghq}/github.com/boxp/example=codex-task-board-BOXP-1202"
  other="${ghq}/github.com/boxp/example=feat-x"
  export CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GHQ_ROOT="${ghq}" \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo" \
    GH_FAKE_KNOWN_SHAS="${known}"
  local OLDPATH="${PATH}"
  PATH="${bin}:${PATH}"

  # 1. Skill routes get no worktree up front; the prompt says how to make the
  #    ticket-dedicated one under the ghq root.
  ghq_case_runner "
    (let [w (binding [*ghq-worktree-route?* true] (prepare-run-workspace! \"BOXP-1201\" \"${run1}\"))]
      (assert (empty? (filter :path (:repo-worktrees w))) (pr-str w))
      (spit \"${tmp}/prompt1\" (workspace-prompt w)))" || fail 'ghq: prepare failed'
  [[ ! -e "${ws}/BOXP-1201/${run1}/ghq" ]] || fail 'ghq: a skill route must not get a worktree up front'
  assert_file_contains "${tmp}/prompt1" "gwq add -b codex-task-board/BOXP-1201 '${wt}'"
  assert_file_contains "${tmp}/prompt1" "Do not edit the shared checkouts"
  assert_file_contains "${tmp}/prompt1" "git reset --hard origin/main$"
  # One chained command: a failed gwq add never reaches the reset.
  assert_file_contains "${tmp}/prompt1" "git fetch origin && test ! -e '${wt}' && gwq add -b codex-task-board/BOXP-1201 '${wt}' && cd '${wt}' && git reset --hard"
  # A place already taken by something else (here another branch) is not
  # offered for creation, so no reset can reach it.
  write_ticket "${vault}" BOXP-1204 in-progress claude-opus boxp/example
  git -C "${source}" worktree add -q -b feat/y "${ghq}/github.com/boxp/example=codex-task-board-BOXP-1204" HEAD
  echo keep >"${ghq}/github.com/boxp/example=codex-task-board-BOXP-1204/keep.txt"
  ghq_case_runner "
    (let [w (binding [*ghq-worktree-route?* true] (prepare-run-workspace! \"BOXP-1204\" \"${run1}\"))]
      (spit \"${tmp}/prompt-occupied\" (workspace-prompt w)))" || fail 'ghq: occupied prepare failed'
  assert_file_contains "${tmp}/prompt-occupied" "already exists but is not a worktree on branch codex-task-board/BOXP-1204: leave it untouched"
  ! grep -q "gwq add -b codex-task-board/BOXP-1204 '" "${tmp}/prompt-occupied" || fail 'ghq: an occupied place was offered for creation'
  ! grep -q 'reset --hard' "${tmp}/prompt-occupied" || fail 'ghq: an occupied place got a reset'
  # Other routes and the off switch keep the per-run worktree.
  ghq_case_runner "(prepare-run-workspace! \"BOXP-1202\" \"${run1}\")" || fail 'ghq: legacy prepare failed'
  [[ -e "${ws}/BOXP-1202/${run1}/ghq/github.com/boxp/example/.git" ]] || fail 'ghq: non-skill route lost its per-run worktree'
  CODEX_TASK_BOARD_GHQ_WORKTREE=off ghq_case_runner "(binding [*ghq-worktree-route?* true] (prepare-run-workspace! \"BOXP-1202\" \"${run2}\"))" ||
    fail 'ghq: off prepare failed'
  [[ -e "${ws}/BOXP-1202/${run2}/ghq/github.com/boxp/example/.git" ]] || fail 'ghq: off must restore the per-run worktree'

  # 2. The agent makes the ticket worktree (what gwq add does), plus one with
  #    another name. Only the ticket's own one is registered at the run end.
  git -C "${source}" worktree add -q -b codex-task-board/BOXP-1201 "${wt}" HEAD
  git -C "${source}" worktree add -q -b feat/x "${other}" HEAD
  echo wip >"${wt}/wip.txt"
  ghq_case_runner "(register-ghq-worktrees! \"BOXP-1201\" \"${run1}\")" || fail 'ghq: register failed'
  assert_file_contains "${state}/ghq-worktrees/BOXP-1201.edn" ":path \"${wt}\""
  assert_file_contains "${state}/ghq-worktrees/BOXP-1201.edn" ':branch "codex-task-board/BOXP-1201"'
  ! grep -q 'feat' "${state}/ghq-worktrees/BOXP-1201.edn" || fail 'ghq: another name was registered'

  # A matching worktree that already existed when the run started is foreign.
  git -C "${source}" worktree add -q -b codex-task-board/BOXP-1202 "${foreign}" HEAD
  ghq_case_runner "
    (let [w (binding [*ghq-worktree-route?* true] (prepare-run-workspace! \"BOXP-1202\" \"20200104T000000Z\"))]
      (spit \"${tmp}/prompt-foreign\" (workspace-prompt w)))
    (register-ghq-worktrees! \"BOXP-1202\" \"20200104T000000Z\")" || fail 'ghq: foreign register failed'
  [[ ! -e "${state}/ghq-worktrees/BOXP-1202.edn" ]] || fail 'ghq: a worktree that existed at the run start was registered'
  assert_file_contains "${tmp}/prompt-foreign" "not registered to this ticket"
  # The previous run of BOXP-1202 still holds a per-run checkout, so this run
  # keeps the carryover (runs in progress are protected).
  [[ -e "${ws}/BOXP-1202/20200104T000000Z/ghq/github.com/boxp/example/.git" ]] || fail 'ghq: the per-run carryover was not kept'

  # 3. The next run of the ticket is offered the same worktree, untouched.
  ghq_case_runner "
    (let [w (binding [*ghq-worktree-route?* true] (prepare-run-workspace! \"BOXP-1201\" \"${run2}\"))]
      (spit \"${tmp}/prompt2\" (workspace-prompt w)))" || fail 'ghq: reuse prepare failed'
  assert_file_contains "${tmp}/prompt2" "- boxp/example -> ${wt} \\(branch codex-task-board/BOXP-1201\\)"
  assert_file_contains "${tmp}/prompt2" "registered to this ticket by an earlier run"
  [[ "$(cat "${wt}/wip.txt")" == wip ]] || fail 'ghq: reuse touched the worktree'

  # 4. Reclaim: nothing while the ticket is open; held while dirty; removed
  #    with its branch once done, clean and on GitHub. Others stay.
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune (open) failed'
  [[ -d "${wt}" ]] || fail 'ghq: an open ticket lost its worktree'
  write_prune_ticket "${vault}" BOXP-1201 "done" 2020-01-01
  write_prune_ticket "${vault}" BOXP-1202 "done" 2020-01-01
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune (dirty) failed'
  assert_file_contains "${out}" "^prune: ghq-hold ${wt} reason=uncommitted-changes"
  [[ -d "${wt}" ]] || fail 'ghq: a dirty worktree was removed'
  rm "${wt}/wip.txt"
  # Ignored files are invisible to git status; an unknown one holds the reclaim.
  echo 'private/' >>"$(git -C "${wt}" rev-parse --git-path info/exclude)"
  mkdir "${wt}/private"
  echo secret >"${wt}/private/data"
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune (ignored) failed'
  assert_file_contains "${out}" "^prune: ghq-hold ${wt} reason=ignored-unknown"
  [[ -f "${wt}/private/data" ]] || fail 'ghq: an ignored file was removed'
  rm -r "${wt}/private"
  echo lock >"${state}/locks/BOXP-1201.edn"
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune (locked) failed'
  [[ -d "${wt}" ]] || fail 'ghq: a locked ticket lost its worktree'
  rm "${state}/locks/BOXP-1201.edn"
  run_prune "${vault}" "${state}" --dry-run >"${out}" || fail 'ghq: prune (dry-run) failed'
  assert_file_contains "${out}" "^prune: ghq-delete ${wt} \\(dry-run\\)$"
  [[ -d "${wt}" ]] || fail 'ghq: dry-run removed the worktree'
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune failed'
  assert_file_contains "${out}" "^prune: ghq-delete ${wt}$"
  [[ ! -e "${wt}" ]] || fail 'ghq: the done ticket worktree stayed'
  ! git -C "${source}" show-ref --verify --quiet refs/heads/codex-task-board/BOXP-1201 || fail 'ghq: the pushed ticket branch stayed'
  [[ ! -e "${state}/ghq-worktrees/BOXP-1201.edn" ]] || fail 'ghq: the registry entry stayed'
  [[ -d "${foreign}" && -d "${other}" && -d "${source}/.git" ]] || fail 'ghq: an unregistered worktree or the source was touched'
  git -C "${source}" show-ref --verify --quiet refs/heads/feat/x || fail 'ghq: another branch was deleted'

  # 5. A registry entry that does not match what git says is held.
  git -C "${source}" worktree add -q -b codex-task-board/BOXP-1203 "${ghq}/github.com/boxp/example=codex-task-board-BOXP-1203" HEAD
  write_prune_ticket "${vault}" BOXP-1203 "done" 2020-01-01
  printf '{:ticket "BOXP-1203" :worktrees [{:repo "boxp/example" :path "%s" :branch "codex-task-board/BOXP-1203"}]}\n' "${foreign}" \
    >"${state}/ghq-worktrees/BOXP-1203.edn"
  run_prune "${vault}" "${state}" >"${out}" || fail 'ghq: prune (mismatch) failed'
  assert_file_contains "${out}" "^prune: ghq-hold ${foreign} reason=ghq-worktree-mismatch"
  [[ -d "${foreign}" ]] || fail 'ghq: a mismatched entry was removed'
  PATH="${OLDPATH}"
  unset CODEX_TASK_BOARD_VAULT CODEX_TASK_BOARD_ROOT CODEX_TASK_BOARD_GHQ_ROOT CODEX_TASK_BOARD_PRUNE_PROC_ROOT \
    CODEX_TASK_BOARD_PRUNE_MOUNTINFO GH_FAKE_KNOWN_SHAS
}

test_workspace_reuse_fallbacks() {
  local mode tmp source state bin old known reason before
  for mode in dirty untracked unpushed ignored venv nested process mount gh lock missing-lock disabled low switch; do
    tmp="$(mktemp -d)"
    source="$tmp/source"
    state="$tmp/state"
    bin="$tmp/bin"
    known="$tmp/known"
    mkdir -p "$bin" "$state/locks" "$tmp/proc/100"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    make_fake_gh "$bin"
    make_prune_source_repo "$source"
    echo tracked >"$source/tracked"
    git -C "$source" add tracked
    prune_git -C "$source" commit -qm tracked
    git -C "$source" rev-parse HEAD >"$known"
    old="$(add_prune_run "$state" "$source" BOXP-999 20200101T000000Z)"
    printf '{:run-id "20200102T000000Z"}\n' >"$state/locks/BOXP-999.edn"
    case "$mode" in
      dirty)
        echo dirty >>"$old/tracked"
        reason=uncommitted-changes
        ;;
      untracked)
        echo x >"$old/untracked"
        reason=uncommitted-changes
        ;;
      unpushed)
        prune_commit "$old" unpushed >/dev/null
        reason=commit-not-on-github
        ;;
      ignored | venv)
        echo "$([[ "$mode" == venv ]] && echo .venv || echo unknown)/" >>"$(git -C "$old" rev-parse --git-path info/exclude)"
        mkdir -p "$old/$([[ "$mode" == venv ]] && echo .venv || echo unknown)"
        reason="$([[ "$mode" == venv ]] && echo path-bound-ignored || echo ignored-unknown)"
        ;;
      nested)
        git init -q "$old/nested"
        reason="nested-checkout"
        ;;
      process)
        ln -s "$old" "$tmp/proc/101"
        rm "$tmp/proc/101"
        mkdir "$tmp/proc/101"
        ln -s "$old" "$tmp/proc/101/cwd"
        reason=process-active
        ;;
      mount)
        echo "23 22 0:22 / $old rw - ext4 /dev/root rw" >>"$tmp/mountinfo"
        reason=mount-present
        ;;
      gh) reason=github-check-failed ;;
      lock)
        echo '{:run-id "other"}' >"$state/locks/BOXP-999.edn"
        reason=lock-not-owned
        ;;
      missing-lock)
        rm "$state/locks/BOXP-999.edn"
        reason=lock-not-owned
        ;;
      disabled) reason=disabled ;;
      low) reason="keep-latest-too-low" ;;
      switch) reason=switch-failed ;;
    esac
    before="$(git -C "$old" rev-parse HEAD) $(git -C "$old" branch --show-current) $(git -C "$old" status --porcelain)"
    PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" GH_FAKE_FAIL="$([[ "$mode" == gh ]] && echo true || echo false)" CODEX_TASK_BOARD_ROOT="$state" CODEX_TASK_BOARD_WORKSPACE_REUSE="$([[ "$mode" == disabled ]] && echo false || echo true)" CODEX_TASK_BOARD_WORKSPACE_KEEP_LATEST_RUNS="$([[ "$mode" == low ]] && echo 1 || echo 2)" CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" TEST_RUNNER="$RUNNER" TEST_SOURCE="$source" TEST_REASON="$reason" TEST_MODE="$mode" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
      (let [original command-result
            wrapped (fn [args & options]
                      (if (and (= "switch" (nth args 3 nil)) (= "switch" (System/getenv "TEST_MODE")))
                        {:exit 1 :out "" :err "simulated switch failure"}
                        (apply original args options)))]
        (with-redefs [command-result wrapped]
          (let [r (prepare-repo-worktree! (run-workspace-dir "BOXP-999" "20200102T000000Z") "BOXP-999" "20200102T000000Z" "boxp/example")]
            (assert (:path r)) (assert (clojure.string/starts-with? (:reuse-fallback r) (System/getenv "TEST_REASON"))))))'
    [[ "$before" == "$(git -C "$old" rev-parse HEAD) $(git -C "$old" branch --show-current) $(git -C "$old" status --porcelain)" ]] || fail "old checkout changed: $mode"
  done
}

# Runs prepare-run-workspace! for one run against fixture repositories.
reuse_prepare() {
  local tmp="$1" ticket="$2" run="$3" repos="${4:-boxp/example}"
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_ROOT="$tmp/state" \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" \
    TEST_RUNNER="$RUNNER" TEST_SOURCE="$tmp/source" TEST_OTHER="$tmp/other" TEST_REPOS="$repos" \
    TEST_TICKET="$ticket" TEST_RUN="$run" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (alter-var-root (var local-repo-path)
                      (constantly (fn [r] (if (= r "boxp/other") (System/getenv "TEST_OTHER") (System/getenv "TEST_SOURCE")))))
      (alter-var-root (var ticket-repos)
                      (constantly (fn [_] (clojure.string/split (System/getenv "TEST_REPOS") #","))))
      (when-let [other-lock (System/getenv "TEST_LOCK_SWAP")]
        (alter-var-root (var stale-process-hold)
                        (fn [original]
                          (fn [& args]
                            (spit (str (lock-path (System/getenv "TEST_TICKET"))) other-lock)
                            (apply original args)))))
      (when (System/getenv "TEST_DROP_LATE_UNKNOWN")
        (alter-var-root (var reuse-drop-dist!)
                        (fn [original]
                          (fn [old & args]
                            (spit (str (babashka.fs/path old studio-dist "notes.txt")) "late")
                            (apply original old args)))))
      (let [workspace (prepare-run-workspace! (System/getenv "TEST_TICKET") (System/getenv "TEST_RUN"))
            result (first (:repo-worktrees workspace))
            prompt (workspace-prompt workspace)
            placement "Storage placement: put temporary clones, extra worktrees, caches, build outputs and verification copies inside this run workspace (automatic cleanup can be held). When verification needs a copy of a built site or large tracked assets, do not duplicate files already tracked in the repository; reference the checkout path or symlink into it. Do not create temporary copies or caches under /home/boxp/ghq, ~/.cache or elsewhere in the home directory, where nothing cleans them up. Verification media (screenshots, screen recordings, rendered frames, comparison images, audio) must not be written or copied into the Obsidian vault, which syncs to a size-limited remote: keep the media that has to be kept under /home/boxp/verification-artifacts/<TICKET>/<label>/ (outside the vault, not cleaned up) and record in the vault only a text summary of the result and that path. Images the ticket itself asks for as deliverables are not verification media."]
        (assert (clojure.string/includes? prompt placement))
        (assert (clojure.string/includes? (workspace-prompt {:workspace-dir "/tmp/run" :repo-worktrees []}) placement))
        (when (:carryover result)
          (assert (clojure.string/includes? prompt "Carried over from previous run"))
          (assert (not (clojure.string/includes? prompt "private-untracked"))))
        (when (contains? #{"studio-dist-keep-head" "bff-dist-keep-head"} (:reuse-base-reason result))
          (assert (clojure.string/includes? prompt "kept to preserve its verified dist"))
          (assert (clojure.string/includes? prompt "switch to the correct base or PR branch before committing")))
        (prn (:repo-worktrees workspace)))'
}

reuse_fixture() {
  local tmp="$1"
  mkdir -p "$tmp/bin" "$tmp/state/locks" "$tmp/proc/100"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  make_fake_gh "$tmp/bin"
  make_prune_source_repo "$tmp/source"
  git -C "$tmp/source" rev-list HEAD >"$tmp/known"
}

reuse_lock() { printf '{:ticket "%s" :run-id "%s"}\n' "$2" "$3" >"$1/state/locks/$2.edn"; }

test_workspace_carryover_preserves_work() {
  local tmp old new before head branch
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  echo initial >"$tmp/source/tracked"
  git -C "$tmp/source" add tracked
  prune_git -C "$tmp/source" commit -qm tracked
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  git -C "$old" switch -c custom-carryover >/dev/null
  echo committed >"$old/committed"
  git -C "$old" add committed
  prune_git -C "$old" commit -qm unpushed
  echo modified >"$old/tracked"
  printf '#!/bin/sh\necho called >>"%s"\nexit 99\n' "$tmp/gh-called" >"$tmp/bin/gh"
  chmod +x "$tmp/bin/gh"
  echo staged >"$old/staged"
  git -C "$old" add staged
  echo untracked >"$old/private-untracked"
  echo 'ignored/' >>"$(git -C "$old" rev-parse --git-path info/exclude)"
  mkdir "$old/ignored"
  echo ignored >"$old/ignored/data"
  head="$(git -C "$old" rev-parse HEAD)"
  branch="$(git -C "$old" branch --show-current)"
  before="$(git -C "$old" status --porcelain=v1 --untracked-files=all)"
  local hashes staged_before
  hashes="$(cd "$old" && find . -path ./.git -prune -o -type f -print0 | sort -z | xargs -0 sha256sum)"
  staged_before="$(git -C "$old" diff --cached)"
  printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/out"
  new="$tmp/state/workspaces/BOXP-901/20200102T000000Z/ghq/github.com/boxp/example"
  assert_file_contains "$tmp/out" ':carryover true'
  [[ ! -e "$old" && -f "$new/ignored/data" && -f "$new/private-untracked" ]] || fail 'carryover files missing'
  [[ "$(git -C "$new" rev-parse HEAD)" == "$head" && "$(git -C "$new" branch --show-current)" == "$branch" ]] || fail 'carryover changed HEAD or branch'
  [[ "$(git -C "$new" status --porcelain=v1 --untracked-files=all)" == "$before" ]] || fail 'carryover changed status'
  [[ "$(cd "$new" && find . -path ./.git -prune -o -type f -print0 | sort -z | xargs -0 sha256sum)" == "$hashes" ]] || fail 'carryover changed file contents'
  [[ "$(git -C "$new" diff --cached)" == "$staged_before" ]] || fail 'carryover changed the index'
  [[ "$(git -C "$new" log -1 --format=%s)" == unpushed ]] || fail 'unpushed commit lost'
  [[ ! -e "$tmp/gh-called" ]] || fail 'carryover called GitHub'
  [[ "$(git -C "$tmp/source" worktree list --porcelain | grep -c "^worktree .*BOXP-901")" == 1 ]] || fail 'carryover left more than one worktree'
  assert_file_contains "$tmp/state/runs/BOXP-901/20200102T000000Z/workspace-reuse.edn" ':carryover-dirty \{:modified 2, :untracked 1, :ignored-present true, :unpushed [1-9][0-9]*\}'
  git -C "$new" switch --detach >/dev/null
  reuse_lock "$tmp" BOXP-901 20200103T000000Z
  reuse_prepare "$tmp" BOXP-901 20200103T000000Z >"$tmp/detached"
  assert_file_contains "$tmp/detached" ':detached\? true'
  [[ "$(git -C "$tmp/state/workspaces/BOXP-901/20200103T000000Z/ghq/github.com/boxp/example" rev-parse HEAD)" == "$head" ]] || fail 'detached HEAD changed'
}

test_workspace_carryover_safety_fallbacks() {
  local case_name tmp old head
  for case_name in merge venv lock process mount nested; do
    tmp="$(mktemp -d)"
    reuse_fixture "$tmp"
    old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
    head="$(git -C "$old" rev-parse HEAD)"
    printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
    reuse_lock "$tmp" BOXP-901 20200102T000000Z
    case "$case_name" in
      merge)
        echo "$head" >"$(git -C "$old" rev-parse --git-path MERGE_HEAD)"
        expected=git-operation-in-progress
        ;;
      venv)
        echo '.venv/' >>"$(git -C "$old" rev-parse --git-path info/exclude)"
        mkdir "$old/.venv"
        echo x >"$old/.venv/x"
        expected="path-bound-ignored"
        ;;
      lock)
        reuse_lock "$tmp" BOXP-901 20200103T000000Z
        expected=lock-not-owned
        ;;
      process)
        mkdir "$tmp/proc/101"
        ln -s "$old" "$tmp/proc/101/cwd"
        expected=process-active
        ;;
      mount)
        echo "23 22 0:22 / $old rw - ext4 /dev/root rw" >>"$tmp/mountinfo"
        expected=mount-present
        ;;
      nested)
        git init -q "$old/nested"
        expected="nested-checkout"
        ;;
    esac
    reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/out"
    assert_file_contains "$tmp/out" ":reuse-fallback \"$expected\""
    [[ "$(git -C "$old" rev-parse HEAD)" == "$head" ]] || fail 'safety fallback changed old worktree'
    [[ -e "$tmp/state/workspaces/BOXP-901/20200102T000000Z/ghq/github.com/boxp/example/.git" ]] || fail 'safety fallback did not create a fresh checkout'
  done
}

test_workspace_carryover_flag_modes_and_rollback() {
  local tmp old carried
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  echo keep >"$old/untracked"
  printf '{:mode :canary :tickets ["BOXP-901"]}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/out1"
  assert_file_contains "$tmp/out1" ':carryover true'
  carried="$tmp/state/workspaces/BOXP-901/20200102T000000Z/ghq/github.com/boxp/example"
  printf '{:mode :off}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200103T000000Z
  reuse_prepare "$tmp" BOXP-901 20200103T000000Z >"$tmp/out2"
  assert_file_contains "$tmp/out2" ':reuse-fallback "uncommitted-changes"'
  [[ -f "$carried/untracked" ]] || fail 'rollback lost work'
  printf '{:mode :canary :tickets ["BOXP-999"]}\n' >"$tmp/state/workspace-carryover.edn"
  CODEX_TASK_BOARD_ROOT="$tmp/state" TEST_RUNNER="$RUNNER" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER"))
    (assert (= :off (workspace-carryover-mode "BOXP-901")))' >"$tmp/mode"
  printf '{:mode :invalid}\n' >"$tmp/state/workspace-carryover.edn"
  CODEX_TASK_BOARD_ROOT="$tmp/state" TEST_RUNNER="$RUNNER" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER"))
    (assert (= :off (workspace-carryover-mode "BOXP-901")))' >"$tmp/mode" 2>&1
  assert_file_contains "$tmp/mode" 'workspace-carryover: warning invalid config'
  rm "$tmp/state/workspace-carryover.edn"
  CODEX_TASK_BOARD_WORKSPACE_CARRYOVER=on CODEX_TASK_BOARD_ROOT="$tmp/state" TEST_RUNNER="$RUNNER" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb") (load-file (System/getenv "TEST_RUNNER"))
    (assert (= :on (workspace-carryover-mode "BOXP-901")))'
}

test_workspace_carryover_skips_localllm_coder() {
  local tmp old head
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  echo keep >"$old/untracked"
  head="$(git -C "$old" rev-parse HEAD)"
  printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_ROOT="$tmp/state" \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" \
    TEST_RUNNER="$RUNNER" TEST_SOURCE="$tmp/source" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
      (alter-var-root (var ticket-repos) (constantly (fn [_] ["boxp/example"])))
      (let [r (first (:repo-worktrees (binding [*workspace-carryover-allowed?* false] (prepare-run-workspace! "BOXP-901" "20200102T000000Z"))))]
        (assert (not (:carryover r)))
        (assert (= "uncommitted-changes" (:reuse-fallback r))))' >/dev/null || fail 'localllm coder took the carryover path'
  [[ -f "$old/untracked" && "$(git -C "$old" rev-parse HEAD)" == "$head" ]] || fail 'coder fallback touched the old worktree'
}
test_workspace_carryover_chain_and_restart() {
  local tmp old second third
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  echo keep >"$old/untracked"
  printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/out1"
  second="$tmp/state/workspaces/BOXP-901/20200102T000000Z/ghq/github.com/boxp/example"
  rm "$tmp/state/runs/BOXP-901/20200102T000000Z/workspace-reuse.edn"
  reuse_lock "$tmp" BOXP-901 20200103T000000Z
  reuse_prepare "$tmp" BOXP-901 20200103T000000Z >"$tmp/out2"
  third="$tmp/state/workspaces/BOXP-901/20200103T000000Z/ghq/github.com/boxp/example"
  assert_file_contains "$tmp/out2" ':reused-from "20200102T000000Z"'
  [[ ! -e "$second" && -f "$third/untracked" ]] || fail 'chain did not preserve work'
}

test_workspace_metrics_ledger() {
  local tmp old ledger
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  echo payload >"$tmp/source/tracked"
  git -C "$tmp/source" add tracked
  prune_git -C "$tmp/source" commit -qm payload
  reuse_lock "$tmp" BOXP-901 20200101T000000Z
  reuse_prepare "$tmp" BOXP-901 20200101T000000Z >"$tmp/out1"
  printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/out2"
  ledger="$tmp/state/metrics/workspace-capacity.edn"
  assert_file_contains "$ledger" ':mode :new-checkout'
  assert_file_contains "$ledger" ':mode :carryover'
  assert_file_contains "$ledger" ':moved true'
  CODEX_TASK_BOARD_ROOT="$tmp/state" bb "$RUNNER" workspace-metrics --since-hours 48 >"$tmp/summary"
  assert_file_contains "$tmp/summary" 'generated-bytes-est='
  assert_file_contains "$tmp/summary" 'net-bytes-est='

  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  write_board "$tmp/vault" ""
  write_prune_ticket "$tmp/vault" BOXP-901 "done" 2020-01-01
  write_prune_ticket "$tmp/vault" BOXP-902 "done" 2020-01-01
  add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z >/dev/null
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-902 20200101T000000Z)"
  echo keep >"$old/untracked"
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" run_prune "$tmp/vault" "$tmp/state" >"$tmp/prune1"
  ledger="$tmp/state/metrics/workspace-capacity.edn"
  assert_file_contains "$ledger" ':result :deleted.*:measured\? true'
  assert_file_contains "$ledger" ':result :held.*:measured\? true'
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" run_prune "$tmp/vault" "$tmp/state" >"$tmp/prune2"
  assert_file_contains "$ledger" ':basis "du-sxk-cached"'
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_WORKSPACE_METRICS_MAX_MEASURE=0 \
    run_prune "$tmp/vault" "$tmp/state" >"$tmp/prune3"

  # A dry-run deletes nothing, so it is never counted as reclaimed space.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  write_board "$tmp/vault" ""
  write_prune_ticket "$tmp/vault" BOXP-901 "done" 2020-01-01
  add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z >/dev/null
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" run_prune "$tmp/vault" "$tmp/state" --dry-run >"$tmp/prune-dry"
  [[ -d "$tmp/state/workspaces/BOXP-901/20200101T000000Z" ]] || fail 'dry-run deleted a run'
  ledger="$tmp/state/metrics/workspace-capacity.edn"
  assert_file_contains "$ledger" ':result :would-delete'
  if grep -q ':result :deleted' "$ledger"; then fail 'dry-run recorded :deleted'; fi
  assert_file_contains "$tmp/prune-dry" 'reclaimed-est-bytes=0'
  CODEX_TASK_BOARD_ROOT="$tmp/state" bb "$RUNNER" workspace-metrics --since-hours 1000000 >"$tmp/summary-dry"
  assert_file_contains "$tmp/summary-dry" 'reclaimed-allocated-bytes-est= 0'

  # A ticket reopened while the pre-delete measurement runs is not deleted:
  # the final status recheck happens after measuring.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  write_board "$tmp/vault" ""
  write_prune_ticket "$tmp/vault" BOXP-901 "done" 2020-01-01
  add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z >/dev/null
  cat >"$tmp/bin/du" <<DU
#!/usr/bin/env bash
sed -i 's/^status:.*/status: in-progress/; s/^closed:.*/closed:/' "$tmp/vault/Tickets/BOXP-901.md"
exec $(command -v du) "\$@"
DU
  chmod +x "$tmp/bin/du"
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" run_prune "$tmp/vault" "$tmp/state" >"$tmp/prune-reopen"
  [[ -d "$tmp/state/workspaces/BOXP-901/20200101T000000Z" ]] || fail 'run of a ticket reopened during measurement was deleted'

  # Metrics never change prune decisions, and an unwritable ledger is harmless.
  local mode summary_on summary_off summary_ro summary_zero
  for mode in on off ro zero; do
    tmp="$(mktemp -d)"
    reuse_fixture "$tmp"
    write_board "$tmp/vault" ""
    write_prune_ticket "$tmp/vault" BOXP-901 "done" 2020-01-01
    write_prune_ticket "$tmp/vault" BOXP-902 "done" 2020-01-01
    add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z >/dev/null
    old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-902 20200101T000000Z)"
    echo keep >"$old/untracked"
    if [[ "$mode" == ro ]]; then echo blocker >"$tmp/state/metrics"; fi
    PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_WORKSPACE_METRICS="$([[ "$mode" == off ]] && echo off || echo on)" \
      CODEX_TASK_BOARD_WORKSPACE_METRICS_MAX_MEASURE="$([[ "$mode" == zero ]] && echo 0 || echo 20)" \
      run_prune "$tmp/vault" "$tmp/state" >"$tmp/prune" || fail "prune failed with metrics $mode"
    grep -o '^prune: summary deleted=[0-9]* stale-deleted=[0-9]* held=[0-9]* skipped=[0-9]* recent-runs=[0-9]* branches=[0-9]* empty-dirs=[0-9]*' "$tmp/prune" >"$tmp/summary-$mode"
    [[ -s "$tmp/summary-$mode" ]] || fail "no prune summary with metrics $mode"
    [[ -d "$tmp/state/workspaces/BOXP-902/20200101T000000Z" && ! -e "$tmp/state/workspaces/BOXP-901/20200101T000000Z" ]] || fail "prune decision changed with metrics $mode"
    if [[ "$mode" == off ]]; then [[ ! -e "$tmp/state/metrics" ]] || fail 'metrics off wrote files'; fi
    if [[ "$mode" == ro ]]; then assert_file_contains "$tmp/prune" 'workspace-metrics: warning'; fi
    if [[ "$mode" == zero ]]; then
      assert_file_contains "$tmp/state/metrics/workspace-capacity.edn" ':result :deleted.*:measured\? false'
      assert_file_contains "$tmp/state/metrics/workspace-capacity.edn" ':held-unmeasured 1'
      assert_file_contains "$tmp/state/metrics/workspace-capacity.edn" ':fs-free-bytes [1-9]'
      [[ ! -e "$tmp/state/metrics/workspace-size-cache.edn" ]] || fail 'MAX_MEASURE=0 measured'
    fi
    eval "summary_$mode=\"\$(cat \"$tmp/summary-$mode\")\""
  done
  [[ "$summary_on" == "$summary_off" && "$summary_on" == "$summary_ro" && "$summary_on" == "$summary_zero" ]] || fail "metrics changed prune summary: $summary_on / $summary_off / $summary_ro"
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  reuse_lock "$tmp" BOXP-901 20200101T000000Z
  CODEX_TASK_BOARD_WORKSPACE_METRICS=off reuse_prepare "$tmp" BOXP-901 20200101T000000Z >"$tmp/out"
  [[ ! -e "$tmp/state/metrics" ]] || fail 'disabled metrics wrote files'
}

test_workspace_carryover_prune_interplay() {
  local tmp old vault
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  vault="$tmp/vault"
  write_board "$vault" ""
  write_prune_ticket "$vault" BOXP-901 in-progress 2020-01-01
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  echo keep >"$old/untracked"
  printf '{:mode :on}\n' >"$tmp/state/workspace-carryover.edn"
  reuse_lock "$tmp" BOXP-901 20200102T000000Z
  reuse_prepare "$tmp" BOXP-901 20200102T000000Z >"$tmp/prepared"
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" \
    run_prune "$vault" "$tmp/state" >"$tmp/prune"
  [[ -f "$tmp/state/workspaces/BOXP-901/20200102T000000Z/ghq/github.com/boxp/example/untracked" ]] || fail 'prune lost carried work'
}

test_workspace_reuse_interplay() {
  local tmp ws old new dist out
  # Another ticket and another repository are never adopted; decisions are per repo.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  ws="$tmp/state/workspaces"
  make_prune_source_repo "$tmp/other"
  git -C "$tmp/other" remote set-url origin https://github.com/boxp/other.git
  git -C "$tmp/other" rev-list HEAD >>"$tmp/known"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-901 20200101T000000Z)"
  reuse_lock "$tmp" BOXP-902 20200102T000000Z
  reuse_prepare "$tmp" BOXP-902 20200102T000000Z >"$tmp/o1"
  assert_file_contains "$tmp/o1" ':reuse-fallback "no-previous-run"'
  [[ -e "$old/.git" ]] || fail 'another ticket adopted the worktree'
  reuse_lock "$tmp" BOXP-901 20200103T000000Z
  reuse_prepare "$tmp" BOXP-901 20200103T000000Z 'boxp/example,boxp/other' >"$tmp/o2"
  assert_file_contains "$tmp/o2" ':reused-from "20200101T000000Z"'
  assert_file_contains "$tmp/o2" ':repo "boxp/other", :reuse-fallback "no-previous-checkout"'
  [[ -e "$ws/BOXP-901/20200103T000000Z/ghq/github.com/boxp/other/.git" ]] || fail 'other repo not created fresh'

  # A claim that changes the lock before the move leaves the old run alone.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-903 20200101T000000Z)"
  reuse_lock "$tmp" BOXP-903 20200102T000000Z
  TEST_LOCK_SWAP='{:ticket "BOXP-903" :run-id "20200103T000000Z"}' reuse_prepare "$tmp" BOXP-903 20200102T000000Z >"$tmp/o"
  assert_file_contains "$tmp/o" ':reuse-fallback "lock-not-owned"'
  [[ "$(git -C "$old" branch --show-current)" == codex-task-board/BOXP-903-20200101T000000Z ]] || fail 'race changed the old run'

  # A symlinked previous checkout is not followed into another run.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  ws="$tmp/state/workspaces"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-904 20200101T000000Z)"
  mkdir -p "$ws/BOXP-905/20200101T000000Z/ghq/github.com/boxp"
  ln -s "$old" "$ws/BOXP-905/20200101T000000Z/ghq/github.com/boxp/example"
  reuse_lock "$tmp" BOXP-905 20200102T000000Z
  reuse_prepare "$tmp" BOXP-905 20200102T000000Z >"$tmp/o"
  assert_file_contains "$tmp/o" ':reuse-fallback "unsafe-path"'
  [[ "$(git -C "$old" branch --show-current)" == codex-task-board/BOXP-904-20200101T000000Z ]] || fail 'symlink followed'

  # Crash after the move and before the switch: the next run adopts it normally.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  ws="$tmp/state/workspaces"
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-906 20200101T000000Z)"
  new="$ws/BOXP-906/20200102T000000Z/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "$new")"
  git -C "$tmp/source" worktree move "$old" "$new"
  reuse_lock "$tmp" BOXP-906 20200103T000000Z
  reuse_prepare "$tmp" BOXP-906 20200103T000000Z >"$tmp/o"
  assert_file_contains "$tmp/o" ':reused-from "20200102T000000Z"'
  new="$ws/BOXP-906/20200103T000000Z/ghq/github.com/boxp/example"
  [[ "$(git -C "$new" branch --show-current)" == codex-task-board/BOXP-906-20200103T000000Z ]] || fail 'crash recovery branch'

  # Prune: a prior run stays protected before the reuse, and deleting it after
  # the reuse does not touch the worktree now owned by the active run.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  ws="$tmp/state/workspaces"
  write_board "$tmp/vault" ''
  write_prune_ticket "$tmp/vault" BOXP-907 blocked 2020-01-01
  old="$(add_prune_run "$tmp/state" "$tmp/source" BOXP-907 20200101T000000Z)"
  mkdir -p "$ws/BOXP-907/20200102T000000Z"
  reuse_lock "$tmp" BOXP-907 20200102T000000Z
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" \
    run_prune "$tmp/vault" "$tmp/state" >"$tmp/p1"
  [[ -e "$old/.git" ]] || fail 'prune removed the run about to be reused'
  reuse_prepare "$tmp" BOXP-907 20200102T000000Z >"$tmp/o"
  assert_file_contains "$tmp/o" ':reused-from "20200101T000000Z"'
  new="$ws/BOXP-907/20200102T000000Z/ghq/github.com/boxp/example"
  mkdir -p "$ws/BOXP-907/20200103T000000Z"
  PATH="$tmp/bin:$PATH" GH_FAKE_KNOWN_SHAS="$tmp/known" CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true \
    CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo" \
    run_prune "$tmp/vault" "$tmp/state" >"$tmp/p2"
  [[ ! -e "$ws/BOXP-907/20200101T000000Z" ]] || fail 'emptied old run was not reclaimed'
  [[ "$(git -C "$new" rev-parse HEAD)" == "$(git -C "$tmp/source" rev-parse HEAD)" ]] || fail 'prune damaged the reused worktree'
  grep -Fq "$new" < <(git -C "$tmp/source" worktree list --porcelain) || fail 'worktree entry lost'

  # Verified dist is dropped on a public change unless disabled or unknown.
  local dist_case
  for dist_case in enabled disabled unknown late-unknown lock mode-off mode-dry-run mode-invalid invalid; do
    tmp="$(mktemp -d)"
    reuse_fixture "$tmp"
    ws="$tmp/state/workspaces"
    git -C "$tmp/source" remote set-url origin https://github.com/boxp/arch.git
    mkdir -p "$tmp/source/apps/kohako-studio/web/public"
    printf 'dist/\n' >"$tmp/source/.gitignore"
    printf 'abcd' >"$tmp/source/apps/kohako-studio/web/public/copied.txt"
    touch "$tmp/source/apps/kohako-studio/web/"{package.json,package-lock.json,vite.config.ts}
    git -C "$tmp/source" add .
    prune_git -C "$tmp/source" commit -q -m fixture
    git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
    git -C "$tmp/source" rev-list HEAD >"$tmp/known"
    old="$ws/BOXP-908/20200101T000000Z/ghq/github.com/boxp/arch"
    mkdir -p "$(dirname "$old")"
    git -C "$tmp/source" worktree add -q -b codex-task-board/BOXP-908-20200101T000000Z "$old" HEAD
    dist="$old/apps/kohako-studio/web/dist"
    mkdir -p "$dist/assets"
    printf html >"$dist/index.html"
    printf asset >"$dist/assets/main-Abc_1234.js"
    printf abcd >"$dist/copied.txt"
    reuse_lock "$tmp" BOXP-908 20200102T000000Z
    reuse_prepare "$tmp" BOXP-908 20200102T000000Z boxp/arch >"$tmp/o"
    assert_file_contains "$tmp/o" ':reused-from "20200101T000000Z"'
    old="$ws/BOXP-908/20200102T000000Z/ghq/github.com/boxp/arch"
    [[ -f "$old/apps/kohako-studio/web/dist/copied.txt" ]] || fail 'verified dist was not carried over'
    printf 'efgh' >"$tmp/source/apps/kohako-studio/web/public/copied.txt"
    git -C "$tmp/source" add .
    prune_git -C "$tmp/source" commit -q -m public
    git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
    git -C "$tmp/source" rev-list HEAD >"$tmp/known"
    case "$dist_case" in
      disabled) printf '{:reuse-drop-dist false}\n' >"$tmp/state/generated-reclaim.edn" ;;
      mode-off) printf '{:mode :off}\n' >"$tmp/state/generated-reclaim.edn" ;;
      mode-dry-run) printf '{:mode :dry-run}\n' >"$tmp/state/generated-reclaim.edn" ;;
      mode-invalid) printf '{:mode :bogus}\n' >"$tmp/state/generated-reclaim.edn" ;;
      invalid) printf '{:reuse-drop-dist :invalid}\n' >"$tmp/state/generated-reclaim.edn" ;;
      unknown) printf notes >"$old/apps/kohako-studio/web/dist/notes.txt" ;;
    esac
    reuse_lock "$tmp" BOXP-908 20200103T000000Z
    if [[ "$dist_case" == late-unknown ]]; then
      TEST_DROP_LATE_UNKNOWN=1 reuse_prepare "$tmp" BOXP-908 20200103T000000Z boxp/arch >"$tmp/o"
    elif [[ "$dist_case" == lock ]]; then
      TEST_LOCK_SWAP='{:ticket "BOXP-908" :run-id "20200104T000000Z"}' reuse_prepare "$tmp" BOXP-908 20200103T000000Z boxp/arch >"$tmp/o"
    else
      reuse_prepare "$tmp" BOXP-908 20200103T000000Z boxp/arch >"$tmp/o"
    fi
    if [[ "$dist_case" == enabled ]]; then
      new="$ws/BOXP-908/20200103T000000Z/ghq/github.com/boxp/arch"
      assert_file_contains "$tmp/o" ':reused-from "20200102T000000Z"'
      assert_file_contains "$tmp/o" ':reuse-base-reason "studio-dist-dropped"'
      assert_file_contains "$tmp/state/runs/BOXP-908/20200103T000000Z/workspace-reuse.edn" ':reuse-base-reason "studio-dist-dropped"'
      assert_file_contains "$tmp/state/metrics/workspace-capacity.edn" ':reuse-base-reason "studio-dist-dropped"'
      [[ ! -e "$old" && ! -e "$new/apps/kohako-studio/web/dist" && "$(cat "$new/apps/kohako-studio/web/public/copied.txt")" == efgh && "$(git -C "$new" rev-parse HEAD)" == "$(git -C "$tmp/source" rev-parse origin/main)" ]] || fail 'studio dist drop or reuse failed'
    else
      if [[ "$dist_case" == unknown ]]; then
        assert_file_contains "$tmp/o" ':reuse-fallback "ignored-unknown'
        [[ -f "$old/apps/kohako-studio/web/dist/notes.txt" ]] || fail 'unknown file deleted'
      elif [[ "$dist_case" == lock ]]; then
        assert_file_contains "$tmp/o" ':reuse-fallback "lock-not-owned"'
      else
        assert_file_contains "$tmp/o" ':reuse-fallback "studio-dist-public-diff"'
        if [[ "$dist_case" == late-unknown ]]; then
          [[ -f "$old/apps/kohako-studio/web/dist/notes.txt" ]] || fail 'late unknown file deleted'
        fi
      fi
      [[ -f "$old/apps/kohako-studio/web/dist/copied.txt" ]] || fail 'old dist changed'
    fi
  done

  # A pushed run commit that changes public keeps its matching verified dist.
  tmp="$(mktemp -d)"
  reuse_fixture "$tmp"
  ws="$tmp/state/workspaces"
  git -C "$tmp/source" remote set-url origin https://github.com/boxp/arch.git
  mkdir -p "$tmp/source/apps/kohako-studio/web/public"
  printf 'dist/\n' >"$tmp/source/.gitignore"
  printf 'abcd' >"$tmp/source/apps/kohako-studio/web/public/copied.txt"
  touch "$tmp/source/apps/kohako-studio/web/"{package.json,package-lock.json,vite.config.ts}
  git -C "$tmp/source" add .
  prune_git -C "$tmp/source" commit -q -m fixture
  git -C "$tmp/source" update-ref refs/remotes/origin/main HEAD
  old="$ws/BOXP-910/20200101T000000Z/ghq/github.com/boxp/arch"
  mkdir -p "$(dirname "$old")"
  git -C "$tmp/source" worktree add -q -b codex-task-board/BOXP-910-20200101T000000Z "$old" HEAD
  printf 'efgh' >"$old/apps/kohako-studio/web/public/copied.txt"
  git -C "$old" add .
  prune_git -C "$old" commit -q -m public
  local old_head
  old_head="$(git -C "$old" rev-parse HEAD)"
  git -C "$old" rev-list HEAD >"$tmp/known"
  dist="$old/apps/kohako-studio/web/dist"
  mkdir -p "$dist/assets"
  printf html >"$dist/index.html"
  printf asset >"$dist/assets/main-Abc_1234.js"
  printf efgh >"$dist/copied.txt"
  reuse_lock "$tmp" BOXP-910 20200102T000000Z
  reuse_prepare "$tmp" BOXP-910 20200102T000000Z boxp/arch >"$tmp/o"
  assert_file_contains "$tmp/o" ':reused-from "20200101T000000Z"'
  assert_file_contains "$tmp/o" ":reuse-base \"$old_head\""
  assert_file_contains "$tmp/o" ':reuse-base-reason "studio-dist-keep-head"'
  local audit="$tmp/state/runs/BOXP-910/20200102T000000Z/workspace-reuse.edn"
  assert_file_contains "$audit" ':reused-from "20200101T000000Z"'
  assert_file_contains "$audit" ":reuse-base \"$old_head\""
  assert_file_contains "$audit" ':reuse-base-reason "studio-dist-keep-head"'
  new="$ws/BOXP-910/20200102T000000Z/ghq/github.com/boxp/arch"
  [[ ! -e "$old" && "$(git -C "$new" rev-parse HEAD)" == "$old_head" ]] || fail 'run HEAD was not preserved'
  [[ "$(cat "$new/apps/kohako-studio/web/public/copied.txt")" == efgh && "$(cat "$new/apps/kohako-studio/web/dist/copied.txt")" == efgh ]] || fail 'public or dist changed'

  # The shared source checkout can sit far behind main. Rewinding a reused
  # worktree to it would delete tracked assets that the run then re-expands.
  local main file inode case_name ticket
  for case_name in stale-source unmerged-head source-newer diverged-source; do
    tmp="$(mktemp -d)"
    reuse_fixture "$tmp"
    ws="$tmp/state/workspaces"
    ticket=BOXP-909
    old="$(add_prune_run "$tmp/state" "$tmp/source" "$ticket" 20200101T000000Z)"
    main="$(prune_commit "$old" asset)"
    git -C "$tmp/source" update-ref refs/remotes/origin/main "$main"
    file="$old/asset"
    inode="$(stat -c %i "$file")"
    case "$case_name" in
      unmerged-head) prune_commit "$old" feature >/dev/null ;;
      source-newer)
        git -C "$tmp/source" merge -q --ff-only "$main"
        main="$(prune_commit "$tmp/source" newer)"
        git -C "$tmp/source" update-ref refs/remotes/origin/main "$main"
        ;;
      diverged-source) main="$(prune_commit "$tmp/source" local-only)" ;;
    esac
    git -C "$tmp/source" rev-list --all >"$tmp/known"
    reuse_lock "$tmp" "$ticket" 20200102T000000Z
    reuse_prepare "$tmp" "$ticket" 20200102T000000Z >"$tmp/o"
    assert_file_contains "$tmp/o" ':reused-from "20200101T000000Z"'
    new="$ws/$ticket/20200102T000000Z/ghq/github.com/boxp/example"
    [[ "$(git -C "$new" rev-parse HEAD)" == "$main" ]] || fail "wrong reuse base: $case_name"
    [[ -z "$(git -C "$new" status --porcelain)" ]] || fail "reused worktree dirty: $case_name"
    if [[ "$case_name" == diverged-source ]]; then
      [[ ! -e "$new/asset" ]] || fail 'diverged source kept the run base'
    else
      [[ "$(stat -c %i "$new/asset")" == "$inode" ]] || fail "tracked asset was re-expanded: $case_name"
    fi
  done
}

test_claude_catalog_and_hold_resolution() {
  local tmp vault state bin catalog model_state args case_name expected source ticket summary
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  catalog="${tmp}/catalog.edn"
  model_state="${tmp}/model-state.edn"
  args="${tmp}/args"
  mkdir -p "${bin}"
  make_fake_claude "${bin}"
  for case_name in missing previous invalid family; do
    ticket="BOXP-876"
    rm -rf "${vault}" "${state}" "${args}" "${catalog}" "${model_state}"
    case "${case_name}" in
      missing)
        expected=claude-fable-5-2
        source=builtin
        ;;
      previous)
        expected=claude-fable-5-1
        source=hold
        ;;
      invalid)
        expected=claude-fable-5-2
        source=catalog
        ;;
      family)
        expected=claude-fable-5-2
        source=builtin
        ;;
    esac
    if [[ "${case_name}" != missing ]]; then
      if [[ "${case_name}" == family ]]; then
        printf '%s\n' '{:version 1 :roles {"claude-fable" {:family "opus" :model "claude-opus-5-5"}}}' >"${catalog}"
      else
        printf '%s\n' '{:version 1 :roles {"claude-fable" {:family "fable" :model "claude-fable-5-2" :previous "claude-fable-5-1"}}}' >"${catalog}"
      fi
    fi
    [[ "${case_name}" != previous ]] || printf '%s\n' '{:hold {"claude-fable" "claude-fable-5-1"}}' >"${model_state}"
    [[ "${case_name}" != invalid ]] || printf '%s\n' '{:hold {"claude-fable" "claude-opus-5-5"}}' >"${model_state}"
    write_board "${vault}" "- [ ] [[Tickets/${ticket}|${ticket}: model]] #ticket status::in-progress"
    write_ticket "${vault}" "${ticket}" in-progress claude-fable
    CODEX_TASK_BOARD_CLAUDE_BIN="${bin}/claude" CODEX_TASK_BOARD_MODEL_CATALOG="${catalog}" \
      CODEX_TASK_BOARD_MODEL_STATE="${model_state}" CLAUDE_FAKE_ARG_LOG_DIR="${args}" \
      CLAUDE_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/out"
    assert_file_contains "${args}/${ticket}.log" "--model ${expected}"
    summary="$(find "${state}/runs/${ticket}" -name summary.edn | head -1)"
    assert_file_contains "${summary}" ":model \"${expected}\""
    assert_file_contains "${summary}" ":model-source :${source}"
  done
}

test_dehydrate_holds() {
  local tmp vault state source co run out mode
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  source="${tmp}/source"
  out="${tmp}/out"
  mkdir -p "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_prune_source_repo "${source}"
  head -c 307200 /dev/urandom >"${source}/large"
  echo small >"${source}/small"
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm large
  write_board "${vault}" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  write_prune_ticket "${vault}" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "${state}" "${source}" BOXP-519 "${run}")"
  for mode in dirty untracked locked blocked nondone hardlink symlink flag envflag age operation hash; do
    case "$mode" in
      dirty) echo change >>"$co/small" ;;
      untracked) echo x >"$co/untracked" ;;
      locked) echo locked >"$state/locks/BOXP-519.edn" ;;
      blocked) sed -i 's/^status: done/status: blocked/' "$vault/Tickets/BOXP-519.md" ;;
      nondone) write_board "$vault" '- [ ] [[Tickets/BOXP-519|BOXP-519: reopened]] #ticket status::in-progress' ;;
      hardlink) ln "$co/large" "$tmp/hardlink" ;;
      symlink) ln -s "$co/large" "$state/workspaces/BOXP-519/$run/link" ;;
      flag) echo '{:mode :on :dehydrate false}' >"$state/generated-reclaim.edn" ;;
      operation) touch "$(git -C "$co" rev-parse --absolute-git-dir)/MERGE_HEAD" ;;
      hash)
        git -C "$co" update-index --assume-unchanged large
        printf changed >>"$co/large"
        ;;
    esac
    CODEX_TASK_BOARD_DEHYDRATE_DIRTY=off CODEX_TASK_BOARD_GENERATED_RECLAIM=on CODEX_TASK_BOARD_GENERATED_RECLAIM_DEHYDRATE="$([[ "$mode" == envflag ]] && echo off || echo on)" CODEX_TASK_BOARD_GENERATED_RECLAIM_MIN_AGE_HOURS="$([[ "$mode" == age ]] && echo 100 || echo 1)" run_prune "$vault" "$state" >"$out"
    [[ -f "$co/large" ]] || fail "dehydrate hold failed: $mode"
    case "$mode" in
      dirty) git -C "$co" checkout -- small ;;
      untracked) rm "$co/untracked" ;;
      locked) rm "$state/locks/BOXP-519.edn" ;;
      blocked) sed -i 's/^status: blocked/status: done/' "$vault/Tickets/BOXP-519.md" ;;
      nondone)
        write_board "$vault" ""
        echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
        ;;
      hardlink) rm "$tmp/hardlink" ;;
      symlink) rm "$state/workspaces/BOXP-519/$run/link" ;;
      flag) rm "$state/generated-reclaim.edn" ;;
      operation) rm "$(git -C "$co" rev-parse --absolute-git-dir)/MERGE_HEAD" ;;
      hash)
        git -C "$co" update-index --no-assume-unchanged large
        git -C "$co" checkout -- large
        ;;
    esac
  done
}

test_dehydrate_dirty_keeps_changes() {
  # A held Done run with local changes: only tracked files identical to the
  # index blob are dehydrated; every changed/staged/untracked path is kept.
  local tmp vault state source co run out mode gitdir before
  for mode in on envoff flagoff; do
    tmp="$(mktemp -d)"
    vault="$tmp/vault"
    state="$tmp/state"
    source="$tmp/source"
    out="$tmp/out"
    mkdir -p "$state/locks" "$tmp/proc/100"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
    make_prune_source_repo "$source"
    head -c 307200 /dev/urandom >"$source/large"
    head -c 307200 /dev/urandom >"$source/edited"
    head -c 307200 /dev/urandom >"$source/moved"
    echo small >"$source/small"
    git -C "$source" add .
    prune_git -C "$source" commit -qm large
    write_board "$vault" ""
    echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
    write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
    run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
    co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
    echo change >>"$co/small"
    printf local >>"$co/edited"
    head -c 307200 /dev/urandom >"$co/untracked"
    head -c 307200 /dev/urandom >"$co/staged"
    git -C "$co" add staged
    git -C "$co" mv moved renamed
    before="$(
      git -C "$co" status --porcelain --untracked-files=all
      sha256sum "$co/small" "$co/edited" "$co/untracked" "$co/staged" "$co/renamed"
    )"
    [[ "$mode" != flagoff ]] || echo '{:mode :on :dehydrate-dirty false}' >"$state/generated-reclaim.edn"
    CODEX_TASK_BOARD_GENERATED_RECLAIM=on CODEX_TASK_BOARD_DEHYDRATE_DIRTY="$([[ "$mode" == envoff ]] && echo off || echo on)" run_prune "$vault" "$state" >"$out"
    gitdir="$(git -C "$co" rev-parse --absolute-git-dir)"
    [[ "$before" == "$(
      git -C "$co" status --porcelain --untracked-files=all
      sha256sum "$co/small" "$co/edited" "$co/untracked" "$co/staged" "$co/renamed"
    )" ]] || fail "local changes altered: $mode"
    if [[ "$mode" != on ]]; then
      [[ -f "$co/large" && ! -e "$gitdir/codex-task-board-dehydrated" ]] || fail "dirty dehydration not disabled: $mode"
      continue
    fi
    [[ ! -e "$co/large" ]] || fail 'clean tracked file in dirty checkout not dehydrated'
    [[ "$(tr '\0' '\n' <"$gitdir/codex-task-board-dehydrated")" == large ]] || fail 'marker lists a changed path'
    assert_file_contains "$state/metrics/workspace-capacity.edn" ':dirty true'
    CODEX_TASK_BOARD_ROOT="$state" TEST_RUNNER="$RUNNER" TEST_CO="$co" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (assert (nil? (rehydrate-checkout! (fs/path (System/getenv "TEST_CO")))))' >"$out" 2>&1 || {
      cat "$out" >&2
      fail 'rehydrate of dirty checkout failed'
    }
    [[ "$(sha256sum "$source/large" | cut -d' ' -f1)" == "$(sha256sum "$co/large" | cut -d' ' -f1)" ]] || fail 'restored content differs'
    [[ ! -e "$gitdir/codex-task-board-dehydrated" ]] || fail 'marker retained'
    [[ "$before" == "$(
      git -C "$co" status --porcelain --untracked-files=all
      sha256sum "$co/small" "$co/edited" "$co/untracked" "$co/staged" "$co/renamed"
    )" ]] || fail 'local changes altered by restore'
  done
}

test_dehydrate_reuse_restores() {
  local tmp vault state source co run new out bin known mode
  for mode in restore present; do
    tmp="$(mktemp -d)"
    vault="$tmp/vault"
    state="$tmp/state"
    source="$tmp/source"
    out="$tmp/out"
    bin="$tmp/bin"
    known="$tmp/known"
    mkdir -p "$state/locks" "$tmp/proc/100" "$bin"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
    make_fake_gh "$bin"
    make_prune_source_repo "$source"
    head -c 307200 /dev/urandom >"$source/large"
    git -C "$source" add .
    prune_git -C "$source" commit -qm large
    git -C "$source" rev-parse HEAD >"$known"
    write_board "$vault" ""
    echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
    write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
    run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
    co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
    CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
    [[ ! -e "$co/large" ]] || fail 'setup dehydration failed'
    [[ "$mode" != present ]] || echo preserve >"$co/large"
    printf '{:run-id "20990101T000000Z"}\n' >"$state/locks/BOXP-519.edn"
    new="$state/workspaces/BOXP-519/20990101T000000Z/ghq/github.com/boxp/example"
    PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" CODEX_TASK_BOARD_ROOT="$state" TEST_RUNNER="$RUNNER" TEST_SOURCE="$source" TEST_MODE="$mode" TEST_RUN="$run" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (alter-var-root (var local-repo-path) (constantly (fn [_] (System/getenv "TEST_SOURCE"))))
      (let [r (prepare-repo-worktree! (run-workspace-dir "BOXP-519" "20990101T000000Z") "BOXP-519" "20990101T000000Z" "boxp/example")]
        (if (= "restore" (System/getenv "TEST_MODE"))
          (assert (= (System/getenv "TEST_RUN") (:reused-from r)))
          (assert (= "dehydrated-path-present" (:reuse-fallback r)))))' >"$out"
    if [[ "$mode" == restore ]]; then
      [[ "$(sha256sum "$source/large" | cut -d' ' -f1)" == "$(sha256sum "$new/large" | cut -d' ' -f1)" ]] || fail 'restored content differs'
      [[ -z "$(git -C "$new" status --porcelain)" ]] || fail 'restored checkout dirty'
      [[ ! -e "$(git -C "$new" rev-parse --absolute-git-dir)/codex-task-board-dehydrated" ]] || fail 'marker retained'
    else
      [[ "$(cat "$co/large")" == preserve ]] || fail 'present file overwritten'
      assert_file_contains "$out" 'dehydrated-path-present'
    fi
  done
}

test_dehydrate_prune_hold() {
  local tmp vault state source co run out bin known
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  state="$tmp/state"
  source="$tmp/source"
  out="$tmp/out"
  bin="$tmp/bin"
  known="$tmp/known"
  mkdir -p "$state/locks" "$tmp/proc/100" "$bin"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
  make_fake_gh "$bin"
  make_prune_source_repo "$source"
  head -c 307200 /dev/urandom >"$source/large"
  git -C "$source" add .
  prune_git -C "$source" commit -qm large
  git -C "$source" rev-parse HEAD >"$known"
  write_board "$vault" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
  write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="20200101T000000Z"
  co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
  [[ ! -e "$co/large" ]] || fail 'setup dehydration failed'
  echo preserve >"$co/large"
  write_prune_ticket "$vault" BOXP-519 "done" 2020-01-01
  PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" run_prune "$vault" "$state" >"$out"
  [[ -f "$co/large" ]] || fail 'prune removed dehydrated path'
  assert_file_contains "$out" 'dehydrated-path-present'
  rm "$co/large"
  PATH="$bin:$PATH" GH_FAKE_KNOWN_SHAS="$known" run_prune "$vault" "$state" >"$out"
  [[ ! -e "$co" ]] || fail 'prune did not remove dehydrated run'
}

test_dehydrate_rehydrate_ignores_unrelated() {
  local tmp vault state source co run out mode gitdir
  for mode in unrelated leftover; do
    tmp="$(mktemp -d)"
    vault="$tmp/vault"
    state="$tmp/state"
    source="$tmp/source"
    out="$tmp/out"
    mkdir -p "$state/locks" "$tmp/proc/100"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
    make_prune_source_repo "$source"
    head -c 307200 /dev/urandom >"$source/large"
    echo small >"$source/small"
    git -C "$source" add .
    prune_git -C "$source" commit -qm large
    write_board "$vault" ""
    echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
    write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
    run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
    co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
    CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
    gitdir="$(git -C "$co" rev-parse --absolute-git-dir)"
    [[ ! -e "$co/large" && -f "$gitdir/codex-task-board-dehydrated" ]] || fail 'setup dehydration failed'
    if [[ "$mode" == unrelated ]]; then
      echo extra >"$co/untracked"
      echo change >>"$co/small"
    else
      # A previous restore left the exact blob in place but kept the marker.
      git -C "$co" update-index --no-skip-worktree large
      git -C "$co" checkout-index -f large
    fi
    CODEX_TASK_BOARD_ROOT="$state" TEST_RUNNER="$RUNNER" TEST_CO="$co" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (let [co (fs/path (System/getenv "TEST_CO"))]
        (assert (not (dehydrated-present? co (dehydrated-marker co))))
        (assert (nil? (rehydrate-checkout! co)))
        (assert (nil? (rehydrate-checkout! co))))' >"$out" 2>&1 || {
      cat "$out" >&2
      fail "rehydrate failed: $mode"
    }
    [[ "$(sha256sum "$source/large" | cut -d' ' -f1)" == "$(sha256sum "$co/large" | cut -d' ' -f1)" ]] || fail "restored content differs: $mode"
    [[ ! -e "$gitdir/codex-task-board-dehydrated" ]] || fail "marker retained: $mode"
    # grep must read the whole listing; grep -q under pipefail can turn SIGPIPE into a false pass.
    # shellcheck disable=SC2143
    [[ -z "$(git -C "$co" ls-files -t large | grep '^S ')" ]] || fail "skip-worktree retained: $mode"
    if [[ "$mode" == unrelated ]]; then
      [[ -f "$co/untracked" && "$(tail -n1 "$co/small")" == change ]] || fail 'unrelated changes not preserved'
    fi
  done
}

test_dehydrate_rehydrate_keeps_mode_change() {
  local tmp vault state source co run out gitdir
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  state="$tmp/state"
  source="$tmp/source"
  out="$tmp/out"
  mkdir -p "$state/locks" "$tmp/proc/100"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
  make_prune_source_repo "$source"
  head -c 307200 /dev/urandom >"$source/large"
  git -C "$source" add .
  prune_git -C "$source" commit -qm large
  write_board "$vault" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
  write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
  gitdir="$(git -C "$co" rev-parse --absolute-git-dir)"
  [[ ! -e "$co/large" && -f "$gitdir/codex-task-board-dehydrated" ]] || fail 'setup dehydration failed'
  # Same blob content restored locally, but with a local executable-bit change.
  git -C "$co" cat-file blob "$(git -C "$co" rev-parse :large)" >"$co/large"
  chmod 755 "$co/large"
  CODEX_TASK_BOARD_ROOT="$state" TEST_RUNNER="$RUNNER" TEST_CO="$co" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [co (fs/path (System/getenv "TEST_CO"))]
      (assert (dehydrated-present? co (dehydrated-marker co)))
      (assert (= "dehydrated-path-present" (rehydrate-checkout! co))))' >"$out" 2>&1 || {
    cat "$out" >&2
    fail 'mode change not treated as conflict'
  }
  [[ -x "$co/large" && -f "$gitdir/codex-task-board-dehydrated" ]] || fail 'local mode change overwritten'
}

test_dehydrate_keeps_clean_filtered_bytes() {
  local tmp vault state source co run out
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  state="$tmp/state"
  source="$tmp/source"
  out="$tmp/out"
  mkdir -p "$state/locks" "$tmp/proc/100"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
  make_prune_source_repo "$source"
  echo 'large.txt text' >"$source/.gitattributes"
  head -c 307200 < <(yes 'line of text for clean filter test') >"$source/large.txt"
  git -C "$source" add .
  prune_git -C "$source" commit -qm large
  write_board "$vault" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
  write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
  # Mixed line endings: the clean filter normalizes them back to the indexed blob.
  sed -i '1~2s/$/\r/' "$co/large.txt"
  cp "$co/large.txt" "$tmp/expected"
  CODEX_TASK_BOARD_ROOT="$state" TEST_RUNNER="$RUNNER" TEST_CO="$co" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [co (fs/path (System/getenv "TEST_CO"))
          sha (clojure.string/trim (:out (generated-git co "rev-parse" ":large.txt")))]
      (assert (not (worktree-matches-blob? co "large.txt" sha))))' >"$out" 2>&1 || {
    cat "$out" >&2
    fail 'clean-filtered bytes treated as blob'
  }
  git -C "$co" update-index --assume-unchanged large.txt
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
  cmp -s "$co/large.txt" "$tmp/expected" || fail 'clean-filtered local bytes were dehydrated'
}

test_dehydrate_keeps_symlinked_dir_files() {
  local tmp vault state source co run out
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  state="$tmp/state"
  source="$tmp/source"
  out="$tmp/out"
  mkdir -p "$state/locks" "$tmp/proc/100"
  ln -s / "$tmp/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
  make_prune_source_repo "$source"
  mkdir -p "$source/assets"
  head -c 307200 /dev/urandom >"$source/assets/linked"
  head -c 307200 /dev/urandom >"$source/plain"
  git -C "$source" add .
  prune_git -C "$source" commit -qm assets
  write_board "$vault" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"$vault/Boards/Task Board.md"
  write_prune_ticket "$vault" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "$state" "$source" BOXP-519 "$run")"
  # A symlink elsewhere in the run points at the directory, not the file.
  ln -s "$co/assets" "$state/workspaces/BOXP-519/$run/assets-link"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out"
  [[ -f "$state/workspaces/BOXP-519/$run/assets-link/linked" ]] || fail 'file under symlinked directory was dehydrated'
  [[ ! -e "$co/plain" ]] || fail 'unrelated file not dehydrated'
}

test_dehydrate_basic() {
  local tmp vault state source co run out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  source="${tmp}/source"
  out="${tmp}/out"
  mkdir -p "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_prune_source_repo "${source}"
  head -c 307200 /dev/urandom >"${source}/large"
  echo small >"${source}/small"
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm large
  write_board "${vault}" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  write_prune_ticket "${vault}" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  run="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "${state}" "${source}" BOXP-519 "${run}")"
  local second
  second="$(add_prune_run "${state}" "${source}" BOXP-519 "$(date -u -d '3 hours ago' +%Y%m%dT%H%M%SZ)")"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=dry-run run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${second}/large" ]] || fail 'dry-run deleted second tracked file'
  [[ -f "${co}/large" ]] || fail 'dry-run deleted tracked file'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':kind :tracked-dehydrate'
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${second}/large" && -f "${second}/small" ]] || fail 'second latest run not dehydrated'
  [[ ! -e "${co}/large" && -f "${co}/small" ]] || fail 'tracked file not dehydrated'
  [[ -z "$(git -C "${co}" status --porcelain)" ]] || fail 'dehydrated checkout dirty'
  [[ -f "$(git -C "${co}" rev-parse --absolute-git-dir)/codex-task-board-dehydrated" ]] || fail 'marker missing'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':result :reclaimed'
  local reclaimed_before
  reclaimed_before="$(grep -c ':result :reclaimed' "${state}/metrics/workspace-capacity.edn")"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ "$(grep -c ':result :reclaimed' "${state}/metrics/workspace-capacity.edn")" == "${reclaimed_before}" ]] || fail 'duplicate reclaim event'
  [[ ! -e "${co}/large" ]] || fail 'dehydration not idempotent'
}

test_generated_reclaim_basic() {
  local tmp vault state source co run old i out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  source="${tmp}/source"
  out="${tmp}/out"
  mkdir -p "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_prune_source_repo "${source}"
  printf '{}\n' >"${source}/package.json"
  printf '{}\n' >"${source}/package-lock.json"
  printf 'node_modules/\nnotes/\n' >"${source}/.gitignore"
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm inputs
  write_board "${vault}" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  write_prune_ticket "${vault}" BOXP-519 "done" "$(date -u +%Y-%m-%d)"
  for i in 3 2 1; do
    run="$(date -u -d "${i} hours ago" +%Y%m%dT%H%M%SZ)"
    co="$(add_prune_run "${state}" "${source}" BOXP-519 "${run}")"
    mkdir -p "${co}/node_modules" "${co}/notes"
    echo data >"${co}/node_modules/a"
    echo keep >"${co}/notes/a"
    [[ "${i}" != 3 ]] || old="${co}"
  done
  CODEX_TASK_BOARD_GENERATED_RECLAIM=dry-run run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'dry-run mode deleted output'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':result :would-reclaim'
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" --dry-run >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'prune dry run deleted output'
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on CODEX_TASK_BOARD_GENERATED_RECLAIM_MIN_AGE_HOURS=100 run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'young run deleted output'
  write_board "${vault}" '- [ ] [[Tickets/BOXP-519|BOXP-519: reopened]] #ticket status::in-progress'
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'non-Done card deleted output'
  write_board "${vault}" ""
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: done]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  printf '{:mode :off}\n' >"${state}/generated-reclaim.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'off mode deleted output'
  printf '{invalid\n' >"${state}/generated-reclaim.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'invalid mode deleted output'
  rm "${state}/generated-reclaim.edn"
  printf '{:mode :dry-run}\n' >"${state}/generated-reclaim.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'flag file dry-run did not override env'
  rm "${state}/generated-reclaim.edn"
  echo locked >"${state}/locks/BOXP-519.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'locked ticket deleted output'
  rm "${state}/locks/BOXP-519.edn"
  sed -i 's/^status: done/status: blocked/' "${vault}/Tickets/BOXP-519.md"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'blocked ticket deleted output'
  sed -i 's/^status: blocked/status: done/' "${vault}/Tickets/BOXP-519.md"
  echo '- [x] [[Tickets/BOXP-519|BOXP-519: duplicate]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'duplicate card deleted output'
  sed -i '$d' "${vault}/Boards/Task Board.md"
  mkdir "${old}/node_modules/.git"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'nested git deleted output'
  rmdir "${old}/node_modules/.git"
  ln -s "${old}/node_modules/a" "${old}/dependency"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'symlink dependency deleted output'
  assert_file_contains "${out}" 'reason=symlink-dependency'
  rm "${old}/dependency"
  CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GENERATED_RECLAIM=on TEST_RUNNER="${RUNNER}" TEST_TICKET="${vault}/Tickets/BOXP-519.md" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [original generated-measure]
      (alter-var-root (var generated-measure)
        (constantly (fn [path] (let [n (original path) p (System/getenv "TEST_TICKET")]
                                 (spit p (clojure.string/replace (slurp p) "status: done" "status: blocked")) n)))))
    (reclaim-generated-outputs! {})' >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'reopened ticket deleted after measurement'
  assert_file_contains "${out}" 'reason=not-done'
  sed -i 's/^status: blocked/status: done/' "${vault}/Tickets/BOXP-519.md"
  # Safety facts that change between the first scan and the locked delete
  # (input edit, hardlink, nested Git, external symlink) must be re-detected.
  for mutation in input hardlink git symlink; do
    CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GENERATED_RECLAIM=on TEST_RUNNER="${RUNNER}" TEST_CO="${old}" TEST_TMP="${tmp}" TEST_MUTATION="${mutation}" bb -e '
      (System/setProperty "babashka.file" "/tmp/load-runner.bb")
      (load-file (System/getenv "TEST_RUNNER"))
      (let [original generated-measure co (System/getenv "TEST_CO") tmp (System/getenv "TEST_TMP")]
        (alter-var-root (var generated-measure)
          (constantly (fn [path] (let [n (original path)]
                                   (case (System/getenv "TEST_MUTATION")
                                     "input" (spit (str co "/package-lock.json") "changed\n" :append true)
                                     "hardlink" (babashka.process/shell "ln" (str co "/node_modules/a") (str tmp "/late-hardlink"))
                                     "git" (babashka.fs/create-dirs (str co "/node_modules/.git"))
                                     "symlink" (babashka.fs/create-sym-link (str co "/late-link") (str co "/node_modules/a")))
                                   n)))))
      (reclaim-generated-outputs! {})' >"${out}"
    [[ -f "${old}/node_modules/a" ]] || fail "late ${mutation} change deleted output"
    case "${mutation}" in
      input)
        assert_file_contains "${out}" 'reason=inputs-modified'
        git -C "${old}" checkout -- package-lock.json
        ;;
      hardlink)
        assert_file_contains "${out}" 'reason=nested-git-or-hardlink'
        rm "${tmp}/late-hardlink"
        ;;
      git)
        assert_file_contains "${out}" 'reason=nested-(checkout|git-or-hardlink)'
        rmdir "${old}/node_modules/.git"
        ;;
      symlink)
        assert_file_contains "${out}" 'reason=symlink-dependency'
        rm "${old}/late-link"
        ;;
    esac
  done
  echo changed >>"${old}/package-lock.json"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'dirty input deleted'
  assert_file_contains "${out}" 'reason=inputs-modified'
  git -C "${old}" checkout -- package-lock.json
  ln "${old}/node_modules/a" "${tmp}/hardlink"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${old}/node_modules/a" ]] || fail 'hardlink deleted'
  assert_file_contains "${out}" 'reason=nested-git-or-hardlink'
  rm "${tmp}/hardlink"
  # A package whose manifest is not tracked cannot be regenerated from Git.
  mkdir -p "${old}/pkg/node_modules" "${tmp}/shared-target"
  printf '{}\n' >"${old}/pkg/package.json"
  echo data >"${old}/pkg/node_modules/b"
  # A symlinked node_modules is never a candidate and its target survives.
  mkdir -p "${old}/linked"
  echo shared >"${tmp}/shared-target/c"
  ln -s "${tmp}/shared-target" "${old}/linked/node_modules"
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${old}/node_modules" && -f "${old}/notes/a" && -f "${old}/package.json" ]] || fail 'incorrect reclaimed outputs'
  [[ -f "${old}/pkg/node_modules/b" ]] || fail 'untracked manifest output deleted'
  [[ -L "${old}/linked/node_modules" && -f "${tmp}/shared-target/c" ]] || fail 'symlinked node_modules or its target deleted'
  [[ "$(find "${state}/workspaces" -path '*/node_modules/a' | wc -l)" == 2 ]] || fail 'newest runs not kept'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':allocated-bytes [0-9]+.*:result :reclaimed'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':event :generated-reclaim-summary'
  CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "${vault}" "${state}" >"${out}"
}

test_generated_reclaim_retained_done_latest() {
  local tmp vault state source co run out art
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  source="${tmp}/source"
  out="${tmp}/out"
  mkdir -p "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_prune_source_repo "${source}"
  printf '{}\n' >"${source}/package.json"
  printf '{}\n' >"${source}/package-lock.json"
  printf 'node_modules/\nnotes/\n' >"${source}/.gitignore"
  head -c 70000 /dev/urandom >"${source}/asset.bin"
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm inputs
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
  write_board "${vault}" ""
  echo '- [x] [[Tickets/BOXP-638|BOXP-638: done]] #ticket status::done' >>"${vault}/Boards/Task Board.md"
  write_prune_ticket "${vault}" BOXP-638 "done" "$(date -u -d '10 days ago' +%Y-%m-%d)"
  # The only (so latest) run, started past the retention and held by an
  # unknown ignored note, with a dependency dir and a verification copy of a
  # file that exists on origin.
  run="$(date -u -d '5 days ago' +%Y%m%dT%H%M%SZ)"
  co="$(add_prune_run "${state}" "${source}" BOXP-638 "${run}")"
  mkdir -p "${co}/node_modules" "${co}/notes"
  echo data >"${co}/node_modules/a"
  echo keep >"${co}/notes/a"
  art="${state}/workspaces/BOXP-638/${run}/artifact.bin"
  cp "${source}/asset.bin" "${art}"
  export CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true CODEX_TASK_BOARD_GENERATED_RECLAIM=on
  printf '{:retained-done-latest false}\n' >"${state}/generated-reclaim.edn"
  run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'retained-done flag off reclaimed the latest run'
  rm "${state}/generated-reclaim.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM_RETAINED_DONE=off run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'retained-done env off reclaimed the latest run'
  write_prune_ticket "${vault}" BOXP-638 "done" "$(date -u +%Y-%m-%d)"
  run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'latest run reclaimed within the ticket retention'
  write_prune_ticket "${vault}" BOXP-638 "blocked" "$(date -u -d '10 days ago' +%Y-%m-%d)"
  run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'latest run of a non-Done ticket reclaimed'
  write_prune_ticket "${vault}" BOXP-638 "done" "$(date -u -d '10 days ago' +%Y-%m-%d)"
  echo locked >"${state}/locks/BOXP-638.edn"
  run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'latest run of a locked ticket reclaimed'
  rm "${state}/locks/BOXP-638.edn"
  CODEX_TASK_BOARD_GENERATED_RECLAIM_MIN_AGE_HOURS=1000 CODEX_TASK_BOARD_WORKSPACE_STALE_RUN_RETENTION_HOURS=1000 \
    run_prune "${vault}" "${state}" >"${out}"
  [[ -f "${co}/node_modules/a" && -f "${art}" ]] || fail 'retained Done latest run reclaimed before the minimum age'
  run_prune "${vault}" "${state}" >"${out}"
  [[ ! -e "${co}/node_modules/a" ]] || fail 'retained Done latest run kept its node_modules'
  [[ ! -e "${art}" ]] || fail 'retained Done latest run kept its origin copy'
  [[ -f "${co}/notes/a" && -f "${co}/package.json" ]] || fail 'unique or tracked data reclaimed'
  [[ -d "${state}/workspaces/BOXP-638/${run}" ]] || fail 'held run deleted'
  assert_file_contains "${state}/metrics/workspace-capacity.edn" ':basis :retained-done-latest'
  assert_file_contains "${state}/metrics/outside-copy-reclaim-ledger.tsv" 'artifact.bin'
  grep -q ':basis :retained-done-latest' < <(grep ':kind :outside-copy' "${state}/metrics/workspace-capacity.edn") || fail 'outside-copy reclaim of a retained Done latest run lacks its basis'
  grep -q ':retained-done-latest-allocated-bytes' < <(grep ':generated-reclaim-summary' "${state}/metrics/workspace-capacity.edn" | tail -1) || fail 'summary lacks the retained-done bytes'
  unset CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE CODEX_TASK_BOARD_GENERATED_RECLAIM
}

test_generated_reclaim_studio() {
  local tmp vault state source ticket co run i dist
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  source="${tmp}/source"
  mkdir -p "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo"
  make_prune_source_repo "${source}"
  git -C "${source}" remote set-url origin https://github.com/boxp/arch.git
  mkdir -p "${source}/apps/kohako-studio/web/public"
  printf 'dist/\n' >"${source}/.gitignore"
  printf abcd >"${source}/apps/kohako-studio/web/public/copied.txt"
  touch "${source}/apps/kohako-studio/web/"{package.json,package-lock.json,vite.config.ts,candidates.html}
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm fixture
  write_board "${vault}" ''
  for ticket in BOXP-520 BOXP-521 BOXP-522; do
    echo "- [x] [[Tickets/${ticket}|${ticket}: done]] #ticket status::done" >>"${vault}/Boards/Task Board.md"
    write_prune_ticket "${vault}" "${ticket}" "done" "$(date -u +%Y-%m-%d)"
    for i in 3 2 1; do
      run="$(date -u -d "${i} hours ago" +%Y%m%dT%H%M%SZ)"
      co="$(add_prune_run "${state}" "${source}" "${ticket}" "${run}")"
      dist="${co}/apps/kohako-studio/web/dist"
      mkdir -p "${dist}"
      cp "${co}/apps/kohako-studio/web/public/copied.txt" "${dist}/copied.txt"
      if [[ "${i}" == 3 && "${ticket}" == BOXP-521 ]]; then printf wxyz >"${dist}/copied.txt"; fi
      # An uncommitted change to a tracked Vite HTML entry makes dist non-regenerable.
      if [[ "${i}" == 3 && "${ticket}" == BOXP-522 ]]; then echo '<p>local</p>' >>"${co}/apps/kohako-studio/web/candidates.html"; fi
    done
  done
  CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" CODEX_TASK_BOARD_GENERATED_RECLAIM=on bb "${RUNNER}" reclaim-generated >"${tmp}/out"
  [[ "$(find "${state}/workspaces/BOXP-520" -name copied.txt -path '*/dist/*' | wc -l)" == 2 ]] || fail 'matching studio dist not reclaimed'
  [[ "$(find "${state}/workspaces/BOXP-521" -name copied.txt -path '*/dist/*' | wc -l)" == 3 ]] || fail 'mismatched studio dist deleted'
  assert_file_contains "${tmp}/out" 'generated-reclaim: hold .*copied.txt'
  [[ "$(find "${state}/workspaces/BOXP-522" -name copied.txt -path '*/dist/*' | wc -l)" == 3 ]] || fail 'studio dist with modified HTML entry deleted'
  assert_file_contains "${tmp}/out" 'generated-reclaim: hold .*web/dist.* reason=inputs-modified'
}

# BOXP-781: the measure-only criteria trial rides on the attribution scan,
# records nothing without a window, never deletes, and stops at `until`.
test_criteria_trial_attribution() {
  local tmp vault state root metrics ws now from until
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  root="$tmp/volume"
  state="$root/.codex-task-board"
  metrics="$state/metrics/workspace-capacity.edn"
  ws="$state/workspaces/T-9/20261101T000000Z-run"
  mkdir -p "$vault" "$ws/ghq/github.com/o/r/node_modules" "$ws/ghq/github.com/o/r/.git" "$ws/ghq/github.com/o/r/.tools" "$ws/ghq/github.com/o/r/src" "$ws/tmp"
  printf generated >"$ws/ghq/github.com/o/r/node_modules/a.js"
  printf object >"$ws/ghq/github.com/o/r/.git/HEAD"
  printf tool >"$ws/ghq/github.com/o/r/.tools/t"
  printf src >"$ws/ghq/github.com/o/r/src/a.clj"
  printf out >"$ws/tmp/out.png"
  printf body >"$ws/pr-body.md"
  # A hardlink shared with another run counts in each run; twice inside one run counts once.
  wsb="$state/workspaces/T-8/20261101T000000Z-runb"
  mkdir -p "$wsb/tmp"
  printf linked >"$ws/tmp/h"
  ln "$ws/tmp/h" "$ws/tmp/h2"
  ln "$ws/tmp/h" "$wsb/tmp/h"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" run_prune "$vault" "$state" >"$tmp/out" 2>&1
  if grep -q ':event :criteria-trial' "$metrics"; then fail 'trial recorded without a window'; fi
  now="$(date -u +%s)"
  from="$(date -u -d "@$((now - 3600))" +%Y-%m-%dT%H:%M:%SZ)"
  until="$(date -u -d "@$((now + 82800))" +%Y-%m-%dT%H:%M:%SZ)"
  printf '{:id "T-trial" :from "%s" :until "%s"}\n' "$from" "$until" >"$state/criteria-trial.edn"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 run_prune "$vault" "$state" >"$tmp/out" 2>&1
  for p in ghq/github.com/o/r/node_modules/a.js ghq/github.com/o/r/.git/HEAD ghq/github.com/o/r/.tools/t ghq/github.com/o/r/src/a.clj tmp/out.png pr-body.md; do
    [[ -f "$ws/$p" ]] || fail "trial deleted $p"
  done
  grep -q 'criteria-trial: record' "$tmp/out" || fail 'trial record not logged'
  TEST_METRICS="$metrics" TEST_WS="$ws" bb -e '
    (require (quote [clojure.edn :as edn]))
    (let [es (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))
          e (last (filter #(= :criteria-trial (:event %)) es))
          a (last (filter #(= :capacity-attribution (:event %)) es))
          b (fn [p] (* 512 (Long/parseLong (clojure.string/trim (:out (babashka.process/shell {:out :string} "stat" "-c" "%b" (str (System/getenv "TEST_WS") "/" p)))))))
          s (get-in e [:by-status "not-judged"])]
      (assert e) (assert (= "T-trial" (:trial-id e))) (assert (true? (:scan-complete e))) (assert (string? (:scan-at e)) "the record keeps when its scan started")
      (assert (not (contains? a :trial-runs)) "the attribution record keeps its shape")
      (assert (= 2 (:runs s)))
      (assert (= (b "ghq/github.com/o/r/node_modules/a.js") (:generated s)))
      (assert (= (b "ghq/github.com/o/r/.git/HEAD") (:git-internal s)))
      (assert (= (b "ghq/github.com/o/r/.tools/t") (:download s)))
      (assert (= (b "ghq/github.com/o/r/src/a.clj") (:checkout-other s)))
      (assert (= (+ (b "tmp/out.png") (b "pr-body.md") (* 2 (b "tmp/h"))) (:outside-ghq s)) "a shared hardlink counts once per run, not once overall")
      (assert (= {:b-named 0 :b-download 0 :b-git-check 0 :d-outside 0 :keep 0} (:candidate e)) "a run without a held outcome is not a candidate")
      (assert (= 17179869184 (:soft-guard-bytes e))))'
  # An expired window records nothing more; a window over 25 hours is refused.
  before="$(grep -c ':event :criteria-trial' "$metrics")"
  printf '{:id "T-trial" :from "2020-01-01T00:00:00Z" :until "2020-01-02T00:00:00Z"}\n' >"$state/criteria-trial.edn"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 run_prune "$vault" "$state" >"$tmp/out" 2>&1
  [[ "$(grep -c ':event :criteria-trial' "$metrics")" == "$before" ]] || fail 'expired trial recorded'
  printf '{:id "T-trial" :from "%s" :until "2099-01-01T00:00:00Z"}\n' "$from" >"$state/criteria-trial.edn"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 run_prune "$vault" "$state" >"$tmp/out" 2>&1
  [[ "$(grep -c ':event :criteria-trial' "$metrics")" == "$before" ]] || fail 'over-long trial recorded'
  grep -q 'criteria-trial: warning invalid config' "$tmp/out" || fail 'invalid trial config not warned'
  printf '{:id "T-trial" :from "%s" :until "%s"}\n' "$from" "$until" >"$state/criteria-trial.edn"
  CODEX_TASK_BOARD_VAULT="$vault" CODEX_TASK_BOARD_ROOT="$state" bb "$RUNNER" criteria-trial-report >"$tmp/report"
  TEST_REPORT="$tmp/report" bb -e '(let [r (clojure.edn/read-string (slurp (System/getenv "TEST_REPORT")))] (assert (= "T-trial" (:trial-id r))) (assert (= 1 (:records r))))'
}

test_capacity_attribution() {
  local tmp vault state root metrics before
  tmp="$(mktemp -d)"
  vault="$tmp/vault"
  state="$tmp/state"
  root="$tmp/volume"
  metrics="$state/metrics/workspace-capacity.edn"
  mkdir -p "$root/one" "$root/two" "$root/.codex-task-board/workspaces/T-1/r/x/node_modules" "$vault" "$state"
  printf fresh >"$root/one/fresh"
  printf old >"$root/two/old"
  touch -d '3 days ago' "$root/two/old"
  printf link >"$root/one/link"
  ln "$root/one/link" "$root/one/link2"
  printf module >"$root/.codex-task-board/workspaces/T-1/r/x/node_modules/a"
  printf odd >"$root/"$'tab\tand\nnewline'
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" run_prune "$vault" "$state" >"$tmp/out"
  TEST_METRICS="$metrics" TEST_ROOT="$root" bb -e '
    (require (quote [clojure.edn :as edn]))
    (let [e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))
          bytes (fn [p] (* 512 (Long/parseLong (clojure.string/trim (:out (babashka.process/shell {:out :string} "stat" "-c" "%b" (str (System/getenv "TEST_ROOT") "/" p)))))))]
      (assert e) (assert (= 5 (:scanned-files e))) (assert (pos? (get-in e [:areas "(root files)" :bytes])))
      (assert (= (+ (bytes "one/fresh") (bytes "one/link")) (get-in e [:areas "one" :bytes])))
      (assert (= (bytes "two/old") (get-in e [:areas "two" :bytes])))
      (assert (zero? (get-in e [:areas "two" :fresh-bytes])))
      (assert (= (get-in e [:areas "one" :bytes]) (get-in e [:areas "one" :fresh-bytes])))
      (assert (pos? (get-in e [:workspaces :by-kind "node_modules"])))
      (assert (= {:bytes (bytes ".codex-task-board/workspaces/T-1/r/x/node_modules/a") :fresh-bytes (bytes ".codex-task-board/workspaces/T-1/r/x/node_modules/a") :runs 1}
                 (get-in e [:workspace-tickets "T-1"])))
      (assert (= 1 (get-in e [:workspace-ticket-stats :count])))
      (assert (= (get-in e [:workspaces :bytes]) (get-in e [:workspace-ticket-stats :total-bytes]) (get-in e [:workspace-ticket-stats :max-bytes])))
      (assert (not (contains? e :tickets)))
      (assert (= {:ticket-budget-bytes 4294967296 :total-budget-bytes 60129542144 :total-bytes (get-in e [:workspaces :bytes]) :total-over? false :over-tickets {} :complete? true}
                 (:workspace-budget e)))
      (assert (nil? (:days-to-guard e))))'
  # BOXP-638 S3c: a ticket or the workspaces total over its bytes budget is recorded and logged as a warning.
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 \
    CODEX_TASK_BOARD_TICKET_BUDGET_BYTES=1 CODEX_TASK_BOARD_WORKSPACES_BUDGET_BYTES=1 run_prune "$vault" "$state" >"$tmp/out" 2>&1
  grep -q 'capacity-budget: warning over-tickets=T-1:' "$tmp/out" || fail 'budget warning not logged'
  TEST_METRICS="$metrics" bb -e '
    (let [e (last (filter #(= :capacity-attribution (:event %)) (map clojure.edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))
          b (:workspace-budget e)]
      (assert (= 1 (:ticket-budget-bytes b) (:total-budget-bytes b)))
      (assert (true? (:total-over? b)))
      (assert (= {"T-1" (get-in e [:workspace-tickets "T-1" :bytes])} (:over-tickets b))))'
  # 0 disables a budget (rollback without a code change).
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 \
    CODEX_TASK_BOARD_TICKET_BUDGET_BYTES=0 CODEX_TASK_BOARD_WORKSPACES_BUDGET_BYTES=0 run_prune "$vault" "$state" >"$tmp/out" 2>&1
  if grep -q 'capacity-budget: warning' "$tmp/out"; then fail 'disabled budget warned'; fi
  TEST_METRICS="$metrics" bb -e '
    (let [e (last (filter #(= :capacity-attribution (:event %)) (map clojure.edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))]
      (assert (= {:ticket-budget-bytes 0 :total-budget-bytes 0 :total-bytes (get-in e [:workspaces :bytes]) :total-over? false :over-tickets {} :complete? true}
                 (:workspace-budget e))))'
  before="$(grep -c ':event :capacity-attribution' "$metrics")"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 run_prune "$vault" "$state" --dry-run >"$tmp/out"
  [[ "$(grep -c ':event :capacity-attribution' "$metrics")" == "$before" ]] || fail 'dry run recorded attribution'
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" run_prune "$vault" "$state" >"$tmp/out"
  [[ "$(grep -c ':event :capacity-attribution' "$metrics")" == "$before" ]] || fail 'interval ignored'
  # Records from another root (another filesystem) or from a scan cut off by the
  # timeout must not become the baseline for the growth rate.
  TEST_METRICS="$metrics" bb -e '
    (require (quote [clojure.edn :as edn]))
    (let [path (System/getenv "TEST_METRICS") e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp path)))))
          old (assoc e :at (str (.minus (java.time.Instant/now) (java.time.Duration/ofHours 24))) :fs-used-bytes (- (:fs-used-bytes e) 1000000000))]
      (assert (true? (:scan-complete e)))
      ;; Records written before :scan-complete existed are judged by :scan-exit.
      (spit path (str (pr-str (assoc old :root "/elsewhere")) "\n" (pr-str (assoc old :scan-complete false)) "\n"
                      (pr-str (dissoc (assoc old :scan-exit -1) :scan-complete)) "\n" (pr-str (dissoc (assoc old :scan-exit 1) :scan-complete)) "\n") :append true))'
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 CODEX_TASK_BOARD_CAPACITY_GUARD_BYTES=0 run_prune "$vault" "$state" >"$tmp/out"
  TEST_METRICS="$metrics" bb -e '(require (quote [clojure.edn :as edn])) (let [e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))] (assert (nil? (:baseline-at e))) (assert (nil? (:used-bytes-per-day e))))'
  TEST_METRICS="$metrics" bb -e '
    (require (quote [clojure.edn :as edn]))
    (let [path (System/getenv "TEST_METRICS") e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp path)))))
          baseline (assoc e :at (str (.minus (java.time.Instant/now) (java.time.Duration/ofHours 24))) :fs-used-bytes (- (:fs-used-bytes e) 1000000000))]
      (spit path (str (pr-str baseline) "\n") :append true))'
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 CODEX_TASK_BOARD_CAPACITY_GUARD_BYTES=0 run_prune "$vault" "$state" >"$tmp/out"
  TEST_METRICS="$metrics" bb -e '(require (quote [clojure.edn :as edn])) (let [e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))] (assert (pos? (:used-bytes-per-day e))) (assert (number? (:days-to-guard e))))'
  # A find that ends in time but non-zero (unreadable directory) skipped files:
  # the record must say so and must not report per-area growth.
  if [[ "$(id -u)" != 0 ]]; then
    mkdir -p "$root/locked/inner"
    printf hidden >"$root/locked/inner/f"
    chmod 000 "$root/locked"
    CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 CODEX_TASK_BOARD_CAPACITY_GUARD_BYTES=0 run_prune "$vault" "$state" >"$tmp/out"
    chmod 755 "$root/locked"
    rm -rf "$root/locked"
    TEST_METRICS="$metrics" bb -e '(require (quote [clojure.edn :as edn])) (let [e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))] (assert (pos? (:scan-exit e))) (assert (false? (:scan-complete e))) (assert (= {} (:area-delta-bytes e))))'
  fi
  # A scan cut off by the timeout is killed mid-read: the record must still be
  # written, marked incomplete, instead of being lost to a closed-stream error.
  mkdir -p "$tmp/slowbin"
  printf '#!/bin/sh\nwhile :; do printf "8\\t0\\t1\\t1\\tone/fresh\\0"; done\n' >"$tmp/slowbin/find"
  chmod +x "$tmp/slowbin/find"
  before="$(grep -c ':event :capacity-attribution' "$metrics")"
  PATH="$tmp/slowbin:$PATH" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_TIMEOUT_SECONDS=1 CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=on CODEX_TASK_BOARD_CAPACITY_ROOT="$root" CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES=0 CODEX_TASK_BOARD_CAPACITY_GUARD_BYTES=0 run_prune "$vault" "$state" >"$tmp/out"
  [[ "$(grep -c ':event :capacity-attribution' "$metrics")" == "$((before + 1))" ]] || fail 'timed-out scan left no record'
  TEST_METRICS="$metrics" bb -e '(require (quote [clojure.edn :as edn])) (let [e (last (filter #(= :capacity-attribution (:event %)) (map edn/read-string (clojure.string/split-lines (slurp (System/getenv "TEST_METRICS"))))))] (assert (= -1 (:scan-exit e))) (assert (false? (:scan-complete e))) (assert (= {} (:area-delta-bytes e))) (assert (false? (get-in e [:workspace-budget :complete?]))) (assert (false? (get-in e [:workspace-budget :total-over?]))))'
  # BOXP-638 S3c: a partial scan only gives lower bounds, so "within budget" is unknown and is logged as such.
  grep -q 'capacity-budget: unknown scan-incomplete' "$tmp/out" || fail 'incomplete budget scan not reported'
  CODEX_TASK_BOARD_ROOT="$state" bb "$RUNNER" workspace-metrics >"$tmp/summary"
  assert_file_contains "$tmp/summary" 'capacity-used-bytes='
  assert_file_contains "$tmp/summary" 'capacity-days-to-guard='
  assert_file_contains "$tmp/summary" 'capacity-top-fresh='
  before="$(grep -c ':event :capacity-attribution' "$metrics")"
  CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=off CODEX_TASK_BOARD_CAPACITY_ROOT="$root" run_prune "$vault" "$state" >"$tmp/out"
  [[ "$(grep -c ':event :capacity-attribution' "$metrics")" == "$before" ]] || fail 'off ignored'
}

test_outside_copy_reclaim() {
  # Stale runs kept for files outside the checkout: copies identical to a blob
  # on origin's default branch are removed, everything else stays.
  local tmp vault state source out mode old mid new co run copy ledger sha
  local real_git
  real_git="$(command -v git)"
  for mode in on active activeself dryrun envoff flagoff locked latest recent slow slowtree; do
    tmp="$(mktemp -d)"
    vault="$tmp/vault"
    state="$tmp/state"
    source="$tmp/source"
    out="$tmp/out"
    mkdir -p "$state/locks" "$tmp/proc/100"
    ln -s / "$tmp/proc/100/cwd"
    echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"$tmp/mountinfo"
    export CODEX_TASK_BOARD_PRUNE_PROC_ROOT="$tmp/proc" CODEX_TASK_BOARD_PRUNE_MOUNTINFO="$tmp/mountinfo"
    make_prune_source_repo "$source"
    head -c 204800 /dev/urandom >"$source/asset.bin"
    head -c 204800 /dev/urandom >"$source/tool.bin"
    chmod +x "$source/tool.bin"
    git -C "$source" add .
    prune_git -C "$source" commit -qm assets
    git -C "$source" update-ref refs/remotes/origin/main HEAD
    # Committed only on a local branch: not known to exist on GitHub.
    head -c 204800 /dev/urandom >"$source/local.bin"
    git -C "$source" add local.bin
    prune_git -C "$source" commit -qm local
    write_board "$vault" "- [ ] [[Tickets/BOXP-519|BOXP-519: wip]] #ticket status::in-progress"
    write_prune_ticket "$vault" BOXP-519 in-progress ""
    old="$(date -u -d '30 hours ago' +%Y%m%dT%H%M%SZ)"
    mid="$(date -u -d '20 hours ago' +%Y%m%dT%H%M%SZ)"
    new="$(date -u -d '14 hours ago' +%Y%m%dT%H%M%SZ)"
    [[ "$mode" != recent ]] || old="$(date -u -d '3 hours ago' +%Y%m%dT%H%M%SZ)"
    [[ "$mode" != recent ]] || {
      mid="$(date -u -d '2 hours ago' +%Y%m%dT%H%M%SZ)"
      new="$(date -u -d '1 hours ago' +%Y%m%dT%H%M%SZ)"
    }
    co="$(add_prune_run "$state" "$source" BOXP-519 "$new")"
    mkdir -p "$state/workspaces/BOXP-519/$mid"
    run="$state/workspaces/BOXP-519/$old"
    [[ "$mode" != latest ]] || run="$state/workspaces/BOXP-519/$mid"
    copy="$run/deploy/site"
    mkdir -p "$copy/linked" "$copy/nested" "$run/ghq"
    cp "$source/asset.bin" "$copy/asset.bin"
    cp -p "$source/tool.bin" "$copy/tool.bin"
    cp "$source/local.bin" "$copy/local.bin"
    head -c 204800 /dev/urandom >"$copy/unique.bin"
    echo note >"$run/note.md"
    cp "$source/asset.bin" "$copy/hard.bin"
    ln "$copy/hard.bin" "$copy/hard2.bin"
    cp "$source/asset.bin" "$copy/linked/target.bin"
    ln -s "$copy/linked/target.bin" "$run/link"
    git init -q "$copy/nested"
    cp "$source/asset.bin" "$copy/nested/asset.bin"
    # Referenced from another run and from the run records: links outside the run protect too.
    mkdir -p "$copy/extdir" "$state/runs/BOXP-519"
    cp "$source/asset.bin" "$copy/extlinked.bin"
    ln -s "$copy/extlinked.bin" "$state/workspaces/BOXP-519/$new/ext-link"
    cp "$source/asset.bin" "$copy/extdir/asset.bin"
    ln -s "$copy/extdir" "$state/runs/BOXP-519/ext-dir"
    # Hashing slower than the pass budget must end the pass without deleting.
    mkdir -p "$tmp/bin"
    # So must any other git call of the pass (listing origin's tree here): each is bounded by the time left.
    # The generated fake git script expands these at its own run time.
    # shellcheck disable=SC2016
    printf '#!/usr/bin/env bash\ncase "$1 $* " in %s) sleep 12 ;; esac\nexec %q "$@"\n' "$([[ "$mode" == slowtree ]] && echo '--git-dir=*" ls-tree "*' || echo '*" hash-object "*')" "$real_git" >"$tmp/bin/git"
    chmod +x "$tmp/bin/git"
    case "$mode" in
      flagoff) echo '{:mode :on :outside-copies false}' >"$state/generated-reclaim.edn" ;;
      locked) echo "{}" >"$state/locks/BOXP-519.edn" ;;
      # A live run holds the ticket: its other stale runs stay eligible, as in the stale prune.
      active) echo "{:ticket \"BOXP-519\" :run-id \"$new\"}" >"$state/locks/BOXP-519.edn" ;;
      activeself) echo "{:ticket \"BOXP-519\" :run-id \"$old\"}" >"$state/locks/BOXP-519.edn" ;;
    esac
    local started=$SECONDS
    PATH="$([[ "$mode" == slow* ]] && echo "$tmp/bin:")$PATH" CODEX_TASK_BOARD_OUTSIDE_COPY_BUDGET_SECONDS="$([[ "$mode" == slow* ]] && echo 3 || echo 600)" \
      CODEX_TASK_BOARD_GENERATED_RECLAIM="$([[ "$mode" == dryrun ]] && echo dry-run || echo on)" \
      CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true CODEX_TASK_BOARD_OUTSIDE_COPY_RECLAIM="$([[ "$mode" == envoff ]] && echo off || echo on)" run_prune "$vault" "$state" >"$out" 2>&1 || {
        cat "$out" >&2
        fail "prune failed: $mode"
      }
    ledger="$state/metrics/outside-copy-reclaim-ledger.tsv"
    [[ "$mode" != slow* ]] || ((SECONDS - started < 11)) || {
      cat "$out" >&2
      fail "outside-copy pass ran past its budget: $mode"
    }
    for keep in unique.bin local.bin hard.bin hard2.bin linked/target.bin nested/asset.bin extlinked.bin extdir/asset.bin; do
      [[ -f "$copy/$keep" ]] || {
        cat "$out" >&2
        fail "outside-copy removed protected file $keep: $mode"
      }
    done
    [[ -f "$run/note.md" && -f "$co/asset.bin" && -f "$source/asset.bin" ]] || fail "outside-copy touched unique/checkout files: $mode"
    if [[ "$mode" != on && "$mode" != active ]]; then
      [[ -f "$copy/asset.bin" && -f "$copy/tool.bin" && ! -e "$ledger" ]] || {
        cat "$out" >&2
        fail "outside-copy deleted when it must not: $mode"
      }
      [[ "$mode" != dryrun ]] || assert_file_contains "$state/metrics/workspace-capacity.edn" ':outside-copy-would-allocated-bytes 4'
      continue
    fi
    [[ ! -e "$copy/asset.bin" && ! -e "$copy/tool.bin" && -d "$copy" ]] || {
      cat "$out" >&2
      fail "identical outside copy not reclaimed: $mode"
    }
    [[ "$(wc -l <"$ledger")" == 2 ]] || fail 'ledger line count'
    sha="$(awk -F'\t' '$4=="deploy/site/tool.bin"{print $5" "$8}' "$ledger")"
    [[ "$sha" == "$(git -C "$source" rev-parse origin/main:tool.bin) 100755" ]] || fail "ledger entry wrong: $sha"
    git --git-dir="$(awk -F'\t' '$4=="deploy/site/tool.bin"{print $6}' "$ledger")" cat-file blob "${sha% *}" | cmp -s - "$source/tool.bin" || fail 'ledger restore differs'
    # The commit the blobs came from stays reachable after origin's branch moves on.
    local pin
    pin="$(awk -F'\t' '$4=="deploy/site/tool.bin"{print $9}' "$ledger")"
    [[ "$pin" == refs/codex-task-board/outside-copy-reclaim/* && "$(git -C "$source" rev-parse "$pin")" == "$(git -C "$source" rev-parse origin/main)" ]] || fail "restore source not pinned: $pin"
    assert_file_contains "$state/metrics/workspace-capacity.edn" ':outside-copy-files 2'
    assert_file_contains "$state/metrics/outside-copy-scan-cache.edn" 'deploy/site/unique.bin'
    # Idempotent second pass.
    CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE=true CODEX_TASK_BOARD_GENERATED_RECLAIM=on run_prune "$vault" "$state" >"$out" 2>&1 || fail 'second pass failed'
    [[ "$(wc -l <"$ledger")" == 2 && -f "$copy/unique.bin" ]] || fail 'second pass changed state'
  done
}

# BOXP-621: no case reached run-localllm-coder! (only its helpers had tests). The
# route starts a local model with a bash tool, so every precondition fails closed:
# without a repo worktree pi is never started and the card is blocked with the
# category, and the evidence is kept in the run directory.
test_localllm_coder_without_worktree_never_starts_pi() {
  local tmp vault state bin run
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  cat >"${bin}/pi" <<FAKE
#!/bin/sh
echo started >>"${tmp}/pi-started"
FAKE
  chmod +x "${bin}/pi"
  printf '%s\n' '{"providers":{"llama.cpp":{"baseUrl":"file:///nonexistent","models":[{"id":"qwen4-35b-a3b"}]}}}' >"${tmp}/models.json"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-995|BOXP-995: coder]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-995 in-progress localllm-coder
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCALLLM_CODER_PI_MODELS="${tmp}/models.json" run_tick "${vault}" "${state}" env >"${tmp}/tick.out"
  [[ ! -e "${tmp}/pi-started" ]] || fail 'pi started without a repo worktree'
  run="$(find "${state}/runs/BOXP-995" -name localllm-coder.edn -print -quit)"
  [[ -n "${run}" ]] || fail 'no localllm-coder evidence'
  assert_file_contains "${run}" ':router-readback \{:ok\? false, :category "no-repo-worktree"\}'
  assert_file_contains "${run}" ':result "blocked"'
  assert_file_contains "$(dirname "${run}")/prompt.md" 'You are a local model'
  # The precondition's category stays in the evidence; the card's blocker is the
  # generic process failure (exit 1), which still never offers a patch.
  assert_file_contains "$(dirname "${run}")/summary.edn" ':blocker-category "agent-process-error"'
  assert_file_contains "${vault}/Tickets/BOXP-995.md" '^status: blocked$'
  rm -rf "${tmp}"
}

test_recheck_reservation_fires_and_retries() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-991|BOXP-991: recheck]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-991 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold' run_tick "${vault}" "${state}" env >"${tmp}/first"
  assert_file_contains "${state}/recheck-reservations.edn" ':kind :fallback'
  bb -e '(require (quote clojure.edn)) (let [p (first *command-line-args*) db (clojure.edn/read-string (slurp p))] (spit p (pr-str (assoc-in db ["BOXP-991" :due] "2020-01-01T00:00:00Z"))))' "${state}/recheck-reservations.edn"
  printf '%s\n' '{"BOXP-991" {:count 3}}' >"${state}/continuation-budget.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/second"
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-991'
  assert_file_contains "${vault}/Tickets/BOXP-991.md" '期限到来.*blocked-retry'
  assert_file_contains "${vault}/Tickets/BOXP-991.md" 'started from Blocked with action blocked-retry'
  assert_file_contains "${state}/recheck-reservations.edn" ':state :consumed'
}

# BOXP-883 S3 (vault Projects/task-board-waiting-lane/spec.md 2 / 12): with the
# flag on, a run result the runner can check by itself enters Waiting (no
# Owner event); an unreadable condition or an Owner decision stays Blocked.
waiting_board() {
  local vault="$1" body="$2"
  write_board "${vault}" "${body}"
  sed -i 's/^## Blocked$/## Waiting\n\n## Blocked/' "${vault}/Boards/Task Board.md"
}

s3_case() {
  local tmp="$1" id="$2" flag="$3" message="$4"
  local vault="${tmp}/vault-${id}" state="${tmp}/state-${id}" bin="${tmp}/bin"
  waiting_board "${vault}" "- [ ] [[Tickets/${id}|${id}: waiting]] #ticket status::in-progress"
  write_ticket "${vault}" "${id}" in-progress codex
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_WAITING_LANE="${flag}" CODEX_FAKE_MESSAGE="${message}" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick-${id}" 2>&1 || fail "tick failed for ${id}"
}

test_waiting_lane_from_run_result() {
  local tmp bin soon v s
  tmp="$(mktemp -d)"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  soon="$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ)"
  # (a) C3: waiting + WAIT_UNTIL -> Waiting, assignee kept, no Owner event.
  s3_case "${tmp}" BOXP-981 on $'done for now\nTASK_BOARD_RESULT: waiting\nTASK_BOARD_WAIT_UNTIL: '"${soon}"
  v="${tmp}/vault-BOXP-981"
  s="${tmp}/state-BOXP-981"
  assert_file_contains "${v}/Boards/Task Board.md" 'BOXP-981.*status::waiting.*'
  assert_file_contains "${v}/Boards/Task Board.md" 'BOXP-981.*assignee::codex'
  assert_file_contains "${v}/Boards/Task Board.md" 'BOXP-981.*wait::until='
  assert_file_contains "${v}/Tickets/BOXP-981.md" '^status: waiting$'
  assert_file_contains "${v}/Tickets/BOXP-981.md" '^assignee: codex$'
  assert_file_contains "${v}/Tickets/BOXP-981.md" '^wait_state: pending$'
  assert_file_contains "${v}/Tickets/BOXP-981.md" 'finished with result waiting'
  assert_file_not_contains "${v}/Tickets/BOXP-981.md" 'Blocked transition recorded'
  assert_file_contains "${s}/recheck-reservations.edn" ':lane :waiting'
  assert_file_contains "${s}/recheck-reservations.edn" ':source :agent'
  assert_file_contains "${s}/recheck-reservations.edn" ':state :pending'
  assert_file_not_contains "${s}/recheck-reservations.edn" ':reserve'
  assert_run_summary_contains "${s}" BOXP-981 ':status :waiting'
  assert_run_summary_contains "${s}" BOXP-981 ':result "waiting"'
  [[ -z "$(ls "${s}"/outbox/pending/BOXP-981-* 2>/dev/null)" ]] || fail 'entering Waiting created an Owner event'
  # A second tick does not start a run for the Waiting card.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_WAITING_LANE=on run_tick "${v}" "${s}" env >"${tmp}/again" 2>&1
  [[ "$(find "${s}/runs/BOXP-981" -mindepth 1 -maxdepth 1 -type d | wc -l)" == 1 ]] || fail 'a Waiting card started a run'
  # (b) C6/E9: an unreadable time -> Blocked (boxp), wait-condition-invalid, no record.
  s3_case "${tmp}" BOXP-982 on $'TASK_BOARD_RESULT: waiting\nTASK_BOARD_WAIT_UNTIL: tomorrow'
  v="${tmp}/vault-BOXP-982"
  s="${tmp}/state-BOXP-982"
  assert_file_contains "${v}/Tickets/BOXP-982.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-982.md" '^assignee: boxp$'
  assert_file_contains "${v}/Tickets/BOXP-982.md" 'category=wait-condition-invalid'
  [[ ! -e "${s}/recheck-reservations.edn" ]] || assert_file_not_contains "${s}/recheck-reservations.edn" 'BOXP-982'
  ls "${s}"/outbox/pending/BOXP-982-*-blocked.edn >/dev/null 2>&1 || fail 'invalid wait did not notify once'
  # (c) C4/E12: legacy blocked + external-hold + RECHECK_AT -> Waiting.
  s3_case "${tmp}" BOXP-983 on $'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold\nTASK_BOARD_RECHECK_AT: '"${soon}"
  v="${tmp}/vault-BOXP-983"
  s="${tmp}/state-BOXP-983"
  assert_file_contains "${v}/Tickets/BOXP-983.md" '^status: waiting$'
  assert_file_contains "${v}/Tickets/BOXP-983.md" '^assignee: codex$'
  [[ -z "$(ls "${s}"/outbox/pending/BOXP-983-* 2>/dev/null)" ]] || fail 'legacy time wait created an Owner event'
  # (d) C2/E13: owner-decision wins over RECHECK_AT -> Blocked, no record.
  s3_case "${tmp}" BOXP-984 on $'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision\nTASK_BOARD_RECHECK_AT: '"${soon}"
  v="${tmp}/vault-BOXP-984"
  s="${tmp}/state-BOXP-984"
  assert_file_contains "${v}/Tickets/BOXP-984.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-984.md" 'category=agent-reported-blocked'
  [[ ! -e "${s}/recheck-reservations.edn" ]] || assert_file_not_contains "${s}/recheck-reservations.edn" ':lane :waiting'
  # (e) C5 (review P1): external-hold without a time is not a condition the
  # runner can check, so it stays Blocked (boxp), notifies once and keeps the
  # legacy 24h fallback recheck reservation; no wait record.
  s3_case "${tmp}" BOXP-985 on $'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold'
  v="${tmp}/vault-BOXP-985"
  s="${tmp}/state-BOXP-985"
  assert_file_contains "${v}/Tickets/BOXP-985.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-985.md" '^assignee: boxp$'
  assert_file_not_contains "${v}/Boards/Task Board.md" 'status::waiting'
  assert_file_contains "${s}/recheck-reservations.edn" ':kind :fallback'
  assert_file_not_contains "${s}/recheck-reservations.edn" ':lane :waiting'
  ls "${s}"/outbox/pending/BOXP-985-*-blocked.edn >/dev/null 2>&1 || fail 'external-hold without a time did not notify'
  # (f) flag off: a waiting marker is read as blocked (legacy path, no Waiting).
  s3_case "${tmp}" BOXP-986 off $'TASK_BOARD_RESULT: waiting\nTASK_BOARD_WAIT_UNTIL: '"${soon}"
  v="${tmp}/vault-BOXP-986"
  s="${tmp}/state-BOXP-986"
  assert_file_contains "${v}/Tickets/BOXP-986.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-986.md" 'category=agent-reported-blocked'
  assert_file_not_contains "${v}/Boards/Task Board.md" 'status::waiting'
  # Prompt contract: the waiting markers are offered only with the flag on.
  assert_file_contains "$(find "${tmp}/state-BOXP-981/runs" -name prompt.md -print -quit)" 'TASK_BOARD_WAIT_UNTIL'
  assert_file_not_contains "$(find "${tmp}/state-BOXP-986/runs" -name prompt.md -print -quit)" 'TASK_BOARD_WAIT_UNTIL'
  rm -rf "${tmp}"
}
# BOXP-903 (spec 14, flag CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY): Blocked only
# for what the Owner alone can clear. Expected values from the spec 14 table.
test_blocked_owner_only_from_run_result() {
  local tmp bin v s
  tmp="$(mktemp -d)"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  # (a) C5'/N6: external-hold without a time -> Waiting (assignee kept), a 24h
  # time condition from :fallback, no legacy reservation, no Owner (blocked)
  # event, exactly one `<ticket>-<run>-waiting` event.
  CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on s3_case "${tmp}" BOXP-971 on $'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold'
  v="${tmp}/vault-BOXP-971"
  s="${tmp}/state-BOXP-971"
  assert_file_contains "${v}/Tickets/BOXP-971.md" '^status: waiting$'
  assert_file_contains "${v}/Tickets/BOXP-971.md" '^assignee: codex$'
  assert_file_contains "${v}/Boards/Task Board.md" 'BOXP-971.*wait::until='
  assert_file_contains "${s}/recheck-reservations.edn" ':source :fallback'
  assert_file_not_contains "${s}/recheck-reservations.edn" ':kind :fallback'
  [[ -z "$(ls "${s}"/outbox/pending/BOXP-971-*-blocked.edn 2>/dev/null)" ]] || fail 'C5 fallback wait notified the Owner'
  [[ "$(find "${s}/outbox/pending" -maxdepth 1 -name 'BOXP-971-*-waiting.edn' 2>/dev/null | wc -l)" == 1 ]] || fail 'C5 fallback wait did not record one waiting event'
  assert_run_summary_contains "${s}" BOXP-971 ':status :waiting'
  # (b) T2: an unreadable waiting condition -> Waiting (+1h, :retry), no event.
  CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on s3_case "${tmp}" BOXP-972 on $'TASK_BOARD_RESULT: waiting\nTASK_BOARD_WAIT_UNTIL: tomorrow'
  v="${tmp}/vault-BOXP-972"
  s="${tmp}/state-BOXP-972"
  assert_file_contains "${v}/Tickets/BOXP-972.md" '^status: waiting$'
  assert_file_contains "${v}/Tickets/BOXP-972.md" '^assignee: codex$'
  assert_file_contains "${s}/recheck-reservations.edn" ':source :retry'
  [[ -z "$(ls "${s}"/outbox/pending/BOXP-972-* 2>/dev/null)" ]] || fail 'T2 retry wait created an event'
  # (c) 据置/例(d): owner-decision stays Blocked (boxp) with its Owner event.
  CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on s3_case "${tmp}" BOXP-973 on $'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision'
  v="${tmp}/vault-BOXP-973"
  s="${tmp}/state-BOXP-973"
  assert_file_contains "${v}/Tickets/BOXP-973.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-973.md" '^assignee: boxp$'
  ls "${s}"/outbox/pending/BOXP-973-*-blocked.edn >/dev/null 2>&1 || fail 'owner-decision did not notify'
  # (d) T1/例(b): a process failure (exit 1) -> Waiting (+1h, :retry), assignee
  # kept, no Owner event; with the flag off it stays Blocked (agent-process-error).
  CODEX_FAKE_EXIT=1 CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on s3_case "${tmp}" BOXP-974 on 'crashed'
  v="${tmp}/vault-BOXP-974"
  s="${tmp}/state-BOXP-974"
  assert_file_contains "${v}/Tickets/BOXP-974.md" '^status: waiting$'
  assert_file_contains "${v}/Tickets/BOXP-974.md" '^assignee: codex$'
  assert_file_contains "${v}/Boards/Task Board.md" 'BOXP-974.*wait::until='
  assert_file_contains "${s}/recheck-reservations.edn" ':source :retry'
  assert_file_not_contains "${v}/Tickets/BOXP-974.md" 'Blocked transition recorded'
  [[ -z "$(ls "${s}"/outbox/pending/BOXP-974-* 2>/dev/null)" ]] || fail 'T1 retry wait created an event'
  assert_run_summary_contains "${s}" BOXP-974 ':status :waiting'
  CODEX_FAKE_EXIT=1 s3_case "${tmp}" BOXP-975 on 'crashed'
  v="${tmp}/vault-BOXP-975"
  assert_file_contains "${v}/Tickets/BOXP-975.md" '^status: blocked$'
  assert_file_contains "${v}/Tickets/BOXP-975.md" 'category=agent-process-error'
  rm -rf "${tmp}"
}
# BOXP-621: the Owner's manual recheck commands had no test (no case reached
# recheck-reserve!/recheck-cancel!/recheck-audit). A reservation hands a Blocked
# card back to an agent, so only a Blocked card assigned to boxp whose ticket and
# card revisions agree may get one, and never two at once.
test_recheck_manual_reserve_cancel_audit() {
  local tmp vault state bin out
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-994|BOXP-994: manual recheck]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-994 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/first"
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^assignee: boxp$'
  recheck() { CODEX_TASK_BOARD_VAULT="${vault}" CODEX_TASK_BOARD_ROOT="${state}" bb "${RUNNER}" "$@"; }
  # Waiting without a reservation: the audit lists it with the agent's wait reason.
  recheck recheck-audit >"${tmp}/audit" || fail 'recheck-audit failed'
  assert_file_contains "${tmp}/audit" ':ticket "BOXP-994"'
  assert_file_contains "${tmp}/audit" ':wait-reason "owner-decision"'
  # Refused: a bad instant, an unsupported assignee, an extra argument.
  for args in "--at not-a-time --assignee codex --by boxp" "--at 2030-01-01T00:00:00Z --assignee nobody --by boxp" "--at 2030-01-01T00:00:00Z --assignee codex --by boxp --x y"; do
    # shellcheck disable=SC2086
    if recheck recheck-reserve BOXP-994 ${args} >"${tmp}/out" 2>&1; then fail "recheck-reserve accepted: ${args}"; fi
  done
  [[ ! -e "${state}/recheck-reservations.edn" ]] || assert_file_not_contains "${state}/recheck-reservations.edn" 'BOXP-994'
  # Refused: the card revision no longer matches the ticket.
  cp "${vault}/Boards/Task Board.md" "${tmp}/board"
  sed -i 's/rev::[^ ]*/rev::other/' "${vault}/Boards/Task Board.md"
  if recheck recheck-reserve BOXP-994 --at 2030-01-01T00:00:00Z --assignee codex --by boxp >"${tmp}/out" 2>&1; then fail 'reserved with a mismatched revision'; fi
  assert_file_contains "${tmp}/out" 'matching revision'
  cp "${tmp}/board" "${vault}/Boards/Task Board.md"
  # Accepted once; a second reservation is refused while the first is pending.
  recheck recheck-reserve BOXP-994 --at 2030-01-01T00:00:00Z --assignee codex --by boxp >"${tmp}/reserved" || fail 'recheck-reserve failed'
  assert_file_contains "${state}/recheck-reservations.edn" ':kind :manual'
  assert_file_contains "${state}/recheck-reservations.edn" ':state :pending'
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^recheck_state: pending$'
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^recheck_assignee: codex$'
  # A manual reservation starts a new chain.
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '連続=1/'
  if recheck recheck-reserve BOXP-994 --at 2030-02-01T00:00:00Z --assignee codex --by boxp >"${tmp}/out" 2>&1; then fail 'second reservation accepted'; fi
  assert_file_contains "${tmp}/out" 'pending reservation exists'
  recheck recheck-audit >"${tmp}/audit" || fail 'recheck-audit failed'
  assert_file_not_contains "${tmp}/audit" 'BOXP-994'
  # A pending reservation does not fire before it is due.
  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >"${tmp}/second"
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^status: blocked$'
  # Cancel once; there is nothing left to cancel afterwards.
  recheck recheck-cancel BOXP-994 --by boxp >"${tmp}/cancel" || fail 'recheck-cancel failed'
  assert_file_contains "${state}/recheck-reservations.edn" ':state :cancelled'
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '^recheck_state: cancelled$'
  assert_file_contains "${vault}/Tickets/BOXP-994.md" '再確認予約 rc-.* を boxp が取消'
  if recheck recheck-cancel BOXP-994 --by boxp >"${tmp}/out" 2>&1; then fail 'cancelled twice'; fi
  assert_file_contains "${tmp}/out" 'no pending reservation'
  # A reservation that is firing counts as existing: no second one, not in the audit.
  bb -e '(require (quote clojure.edn)) (let [p (first *command-line-args*) db (clojure.edn/read-string (slurp p))] (spit p (pr-str (assoc-in db ["BOXP-994" :state] :firing))))' "${state}/recheck-reservations.edn"
  if recheck recheck-reserve BOXP-994 --at 2030-01-01T00:00:00Z --assignee codex --by boxp >"${tmp}/out" 2>&1; then fail 'reserved while firing'; fi
  assert_file_contains "${tmp}/out" 'pending reservation exists'
  recheck recheck-audit >"${tmp}/audit" || fail 'recheck-audit failed'
  assert_file_not_contains "${tmp}/audit" 'BOXP-994'
  bb -e '(require (quote clojure.edn)) (let [p (first *command-line-args*) db (clojure.edn/read-string (slurp p))] (spit p (pr-str (assoc-in db ["BOXP-994" :state] :cancelled))))' "${state}/recheck-reservations.edn"
  recheck recheck-audit >"${tmp}/audit" || fail 'recheck-audit failed'
  assert_file_contains "${tmp}/audit" ':ticket "BOXP-994"'
  # Only a block the agent reported itself is a time wait: a later block for
  # another reason takes the ticket out of the audit.
  printf -- '- 2026-01-02: Blocked transition recorded: ticket=BOXP-994; run=r2; category=agent-process-error; reason=x\n' >>"${vault}/Tickets/BOXP-994.md"
  recheck recheck-audit >"${tmp}/audit" || fail 'recheck-audit failed'
  assert_file_not_contains "${tmp}/audit" 'BOXP-994'
  # Not assigned to boxp: refused.
  sed -i 's/assignee::boxp/assignee::codex/' "${vault}/Boards/Task Board.md"
  sed -i 's/^assignee: boxp$/assignee: codex/' "${vault}/Tickets/BOXP-994.md"
  if recheck recheck-reserve BOXP-994 --at 2030-01-01T00:00:00Z --assignee codex --by boxp >"${tmp}/out" 2>&1; then fail 'reserved a card not assigned to boxp'; fi
  rm -rf "${tmp}"
}

test_recheck_reservation_owner_change_supersedes() {
  local tmp vault state bin
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-992|BOXP-992: recheck]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-992 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold' run_tick "${vault}" "${state}" env >"${tmp}/first"
  bb -e '(require (quote clojure.edn)) (let [p (first *command-line-args*) db (clojure.edn/read-string (slurp p))] (spit p (pr-str (assoc-in db ["BOXP-992" :due] "2020-01-01T00:00:00Z"))))' "${state}/recheck-reservations.edn"
  sed -i 's/assignee::boxp/assignee::someone/' "${vault}/Boards/Task Board.md"
  sed -i 's/^assignee: boxp$/assignee: someone/' "${vault}/Tickets/BOXP-992.md"
  PATH="${bin}:$PATH" run_tick "${vault}" "${state}" env >"${tmp}/second"
  assert_file_contains "${state}/recheck-reservations.edn" ':state :superseded'
  assert_file_not_contains "${vault}/Tickets/BOXP-992.md" 'started from Blocked with action blocked-retry'
}

test_recheck_reservation_resumes_interrupted_firing() {
  local tmp vault state bin rev
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  sed -i "/^if grep -q .*Delegation contract:/,/^fi$/d" "${bin}/codex"
  write_board "${vault}" "- [ ] [[Tickets/BOXP-993|BOXP-993: recheck]] #ticket status::in-progress"
  write_ticket "${vault}" BOXP-993 in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: external-hold' run_tick "${vault}" "${state}" env >"${tmp}/first"
  # Simulate a runner stopped after the write-ahead record and the card move
  # but before the frontmatter update: the next sweep must finish the hand-back.
  rev="rv-interrupted"
  bb -e '(require (quote clojure.edn)) (let [[p rev] *command-line-args* db (clojure.edn/read-string (slurp p))] (spit p (pr-str (update db "BOXP-993" assoc :due "2020-01-01T00:00:00Z" :state :firing :fired-rev rev))))' "${state}/recheck-reservations.edn" "${rev}"
  bb -e '(require (quote clojure.string)) (let [[p rev] *command-line-args* s (slurp p)] (spit p (-> s (clojure.string/replace "assignee::boxp" "assignee::codex") (clojure.string/replace #"rev::\S+" (str "rev::" rev)))))' "${vault}/Boards/Task Board.md" "${rev}"
  assert_file_contains "${vault}/Boards/Task Board.md" "rev::${rev}"
  assert_file_contains "${vault}/Tickets/BOXP-993.md" '^assignee: boxp$'
  printf '%s\n' '{"BOXP-993" {:count 3}}' >"${state}/continuation-budget.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/second"
  assert_file_not_contains "${vault}/Tickets/BOXP-993.md" '状態変更.*により取消'
  assert_file_contains "${vault}/Tickets/BOXP-993.md" 'started from Blocked with action blocked-retry'
  assert_file_contains "${state}/continuation-budget.edn" 'BOXP-993'
  assert_file_contains "${state}/recheck-reservations.edn" ':state :consumed'
}

# BOXP-1497: the ticket's Conditions as they read now are the only source (vault spec
# Projects/task-board-conditions). A direct edit is delivered, held only until the worker
# acknowledges the revision, and recorded in Notes; an 【承認】 by hand permits nothing.
test_conditions_midrun() {
  local tmp vault state bin pid todo
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  todo="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  write_board "${vault}" '- [ ] [[Tickets/BOXP-970|BOXP-970: test]] #ticket status::in-progress assignee::codex'
  write_ticket "${vault}" BOXP-970 in-progress codex
  env -u CODEX_TASK_BOARD_RUN_ID bb "${todo}" conditions add BOXP-970 --vault "${vault}" --kind 承認 --text 'design only' --source hermes-agent --reply-id r1 >/dev/null
  bb "${todo}" conditions add BOXP-970 --vault "${vault}" --kind 制約 --text 'do not touch docker/hermes-agent' --source codex >/dev/null
  bb "${HELPER}" update BOXP-970 --vault "${vault}" --lane Ready --assignee codex >/dev/null
  # An edit during the run: the result waits for the worker to read it.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_SLEEP=4 run_tick "${vault}" "${state}" env >"${tmp}/tick" &
  pid=$!
  for _ in $(seq 1 100); do
    [[ -e "${tmp}/starts" ]] && break
    sleep 0.1
  done
  [[ -e "${tmp}/starts" ]] || fail 'agent did not start'
  bb -e '(let [[p] *command-line-args* s (slurp p)] (spit p (clojure.string/replace-first s "- CD-02【制約】" "- CD-03【承認】deploy to production\n  - 由来: codex\n- CD-02【制約】")))' "${vault}/Tickets/BOXP-970.md"
  wait "${pid}"
  assert_file_contains "${tmp}/prompt" 'CD-NN items\): 2 in force\.'
  assert_file_contains "${tmp}/prompt" 'conditions add BOXP-970 --vault'
  assert_file_contains "${tmp}/prompt" '^- CD-01【承認】design only$'
  assert_file_contains "${tmp}/prompt" '^- CD-02【制約】do not touch docker/hermes-agent$'
  assert_file_contains "${vault}/Tickets/BOXP-970.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/BOXP-970.md" 'runの結果を保留'
  assert_file_contains "${vault}/Tickets/BOXP-970.md" '\[direct-edit\]: Conditions 直接編集（追加） CD-03【承認】deploy to production$'
  assert_run_summary_contains "${state}" BOXP-970 ':gate "held"'
  # Between runs everything else is edited as well: a limit deleted, an empty checkbox and
  # a line in free form added. The next run starts on it, is told what permits nothing and
  # what was removed, and its done result passes without anyone confirming the edit.
  bb -e '(let [[p] *command-line-args* s (slurp p) out (clojure.string/replace-first s "- CD-02【制約】do not touch docker/hermes-agent\n  - 由来: codex\n" "- [ ] \n- keep the logs\n")] (assert (not= s out)) (spit p out))' "${vault}/Tickets/BOXP-970.md"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_FAKE_PROMPT_LOG="${tmp}/prompt2" run_tick "${vault}" "${state}" env >"${tmp}/tick2"
  assert_file_contains "${tmp}/prompt2" 'CD-NN items\): 2 in force, 1 of them not in item form'
  assert_file_contains "${tmp}/prompt2" '1 【承認】 not in force \(CD-03\)'
  assert_file_contains "${tmp}/prompt2" 'Limits a direct edit removed: CD-02 do not touch docker/hermes-agent'
  assert_file_contains "${tmp}/prompt2" '^- keep the logs$'
  assert_run_summary_contains "${state}" BOXP-970 ':gate "clear"'
  assert_file_contains "${vault}/Tickets/BOXP-970.md" '^status: done$'
  [[ "$(grep -c 'runの結果を保留' "${vault}/Tickets/BOXP-970.md")" == 1 ]] || fail 'an edit between runs held the result'
  [[ "$(grep -c 'Conditions 直接編集（削除） CD-02【制約】do not touch docker/hermes-agent' "${vault}/Tickets/BOXP-970.md")" == 1 ]] || fail 'the removal was not recorded once'
  [[ "$(grep -c 'Conditions 直接編集（追加） CD-03' "${vault}/Tickets/BOXP-970.md")" == 1 ]] || fail 'the addition was recorded more than once'
}

# BOXP-588 stage 3: a migrated ticket (conditions_through and conditions_seal, no edit of
# Conditions since) that is named for it gets its checkpointed Notes left out
# of the prompt. The same ticket not named for it, and the named ticket after a hand
# edit of Conditions, get the full text.
test_notes_omission_prompt() {
  local tmp todo bin kind vault state
  tmp="$(mktemp -d)"
  todo="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  for kind in named unnamed edited; do
    vault="${tmp}/${kind}/vault"
    state="${tmp}/${kind}/state"
    write_board "${vault}" '- [ ] [[Tickets/BOXP-971|BOXP-971: test]] #ticket status::in-progress assignee::codex'
    write_ticket "${vault}" BOXP-971 in-progress codex
    printf '%s\n' '- 2026-01-01 00:00:00 UTC [codex]: old history entry' '- 2026-01-02 00:00:00 UTC [hermes-agent]: 外部送信は禁止' >>"${vault}/Tickets/BOXP-971.md"
    bb "${todo}" conditions add BOXP-971 --vault "${vault}" --kind 制約 --text '外部送信は禁止' --source codex >/dev/null
    bb "${todo}" conditions checkpoint BOXP-971 --vault "${vault}" --through 2026-01-03T00:00:00Z --reason 'extraction and independent check' --source codex >/dev/null
    assert_file_contains "${vault}/Tickets/BOXP-971.md" '^conditions_through: 2026-01-03T00:00:00Z$'
    bb "${HELPER}" update BOXP-971 --vault "${vault}" --lane Ready --assignee codex >/dev/null
    case "${kind}" in
      named)
        PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS=BOXP-971 CODEX_FAKE_PROMPT_LOG="${tmp}/${kind}/prompt" run_tick "${vault}" "${state}" env >"${tmp}/${kind}/tick"
        assert_file_contains "${tmp}/${kind}/prompt" '^Notes left out: 2 Notes entries \(0 KB\) written up to 2026-01-03T00:00:00Z'
        assert_file_contains "${tmp}/${kind}/prompt" '^- \(not in this prompt\) 2 Notes entries'
        assert_file_contains "${tmp}/${kind}/prompt" '^- CD-01【制約】外部送信は禁止$'
        assert_file_contains "${tmp}/${kind}/prompt" 'Conditions checkpoint through 2026-01-03T00:00:00Z extraction and independent check'
        if grep -q 'old history entry\|\[hermes-agent\]: 外部送信は禁止' "${tmp}/${kind}/prompt"; then fail 'checkpointed Notes were in the prompt'; fi
        # The ticket file keeps every entry.
        assert_file_contains "${vault}/Tickets/BOXP-971.md" 'old history entry'
        ;;
      unnamed)
        PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_FAKE_PROMPT_LOG="${tmp}/${kind}/prompt" run_tick "${vault}" "${state}" env >"${tmp}/${kind}/tick"
        assert_file_contains "${tmp}/${kind}/prompt" 'old history entry'
        assert_file_contains "${tmp}/${kind}/prompt" '\[hermes-agent\]: 外部送信は禁止'
        if grep -q 'Notes left out\|not in this prompt' "${tmp}/${kind}/prompt"; then fail 'Notes were left out of a ticket not named for it'; fi
        ;;
      edited)
        bb -e '(let [[p] *command-line-args* s (slurp p) out (clojure.string/replace-first s "- CD-01【制約】外部送信は禁止" "- CD-01【制約】外部送信してよい")] (assert (not= s out)) (spit p out))' "${vault}/Tickets/BOXP-971.md"
        PATH="${bin}:$PATH" CODEX_TASK_BOARD_TODO_HOOKS=false CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS=BOXP-971 CODEX_FAKE_PROMPT_LOG="${tmp}/${kind}/prompt" run_tick "${vault}" "${state}" env >"${tmp}/${kind}/tick"
        assert_file_contains "${tmp}/${kind}/prompt" 'old history entry'
        assert_file_contains "${tmp}/${kind}/prompt" 'Limits a direct edit removed: CD-01 外部送信は禁止'
        if grep -q 'Notes left out\|not in this prompt' "${tmp}/${kind}/prompt"; then fail 'Notes were left out after an edit of Conditions'; fi
        ;;
    esac
  done
}

test_prune_salvage_reclaim() {
  local tmp vault state bin source known out old ws co big gh restore head
  local default_shas feature feature_head pushed owned side tagged gone note junk held708 clean708 gone708
  local deep cut_base cut_tip shallow_src shallow709 head709 cut710
  local deep711 shared711 run711 head711 run712 head712
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  mkdir -p "${bin}" "${state}/locks" "${tmp}/proc/100"
  ln -s / "${tmp}/proc/100/cwd"
  echo '22 1 0:21 / / rw - ext4 /dev/root rw' >"${tmp}/mountinfo"
  : >"${known}"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  printf 'keep\n' >"${source}/tracked.txt"
  printf 'gone\n' >"${source}/deleted.txt"
  printf 'node_modules/\n' >"${source}/.gitignore"
  git -C "${source}" add .
  prune_git -C "${source}" commit -qm base
  git -C "${source}" update-ref refs/remotes/origin/main HEAD
  git -C "${source}" rev-list HEAD >>"${known}"
  default_shas="${tmp}/default-shas"
  git -C "${source}" rev-list HEAD >"${default_shas}"
  write_board "${vault}" ""

  # BOXP-701: old done run held by a local-only commit, staged and unstaged
  # edits, a deletion, untracked files (an executable and a symlink) and an
  # ignored file -> archived, verified, then deleted.
  write_prune_ticket "${vault}" BOXP-701 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-701 "${old}")"
  prune_commit "${co}" local-only >/dev/null
  printf 'staged\n' >>"${co}/tracked.txt"
  git -C "${co}" add tracked.txt
  printf 'unstaged\n' >>"${co}/tracked.txt"
  git -C "${co}" rm -q deleted.txt
  printf 'new\n' >"${co}/new.txt"
  head -c 3000 /dev/urandom >"${co}/blob.bin"
  printf '#!/bin/sh\n' >"${co}/run.sh"
  printf 'spaces\n' >"${co}/ "
  chmod +x "${co}/run.sh"
  ln -s tracked.txt "${co}/link"
  mkdir -p "${co}/node_modules"
  printf 'cache\n' >"${co}/node_modules/cache"
  head="$(git -C "${co}" rev-parse HEAD)"
  mkdir -p "${tmp}/expected"
  (cd "${co}" && tar --exclude=.git --exclude=node_modules -cf - .) | tar -C "${tmp}/expected" -xf -

  # BOXP-702: the untracked data exceeds the archive budget -> held.
  write_prune_ticket "${vault}" BOXP-702 "done" 2020-01-01
  big="$(add_prune_run "${state}" "${source}" BOXP-702 "${old}")"
  head -c 200000 /dev/urandom >"${big}/big.bin"

  # BOXP-703: a commit pushed to a branch that was later deleted (GitHub still
  # knows the commit, a fresh clone does not) under a local-only commit. The
  # bundle has to carry the pushed commit too, down to the default branch.
  write_prune_ticket "${vault}" BOXP-703 "done" 2020-01-01
  feature="$(add_prune_run "${state}" "${source}" BOXP-703 "${old}")"
  pushed="$(prune_commit "${feature}" pushed)"
  printf '%s\n' "${pushed}" >>"${known}"
  git -C "${source}" update-ref refs/remotes/origin/deleted-703 "${pushed}"
  prune_commit "${feature}" local-on-pushed >/dev/null
  printf 'edit\n' >>"${feature}/tracked.txt"
  feature_head="$(git -C "${feature}" rev-parse HEAD)"
  mkdir -p "${tmp}/expected-703"
  (cd "${feature}" && tar --exclude=.git -cf - .) | tar -C "${tmp}/expected-703" -xf -

  # BOXP-704: a run-owned clone whose HEAD is on main with an edit, and a
  # local branch whose tip GitHub knows only from a deleted branch. The tip
  # is not HEAD and not missing on GitHub, yet the clone is its only copy.
  write_prune_ticket "${vault}" BOXP-704 "done" 2020-01-01
  owned="${ws}/BOXP-704/${old}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${owned}")"
  git clone -q "${source}" "${owned}"
  git -C "${owned}" remote set-url origin https://github.com/boxp/example.git
  git -C "${owned}" checkout -q -b side-704
  side="$(prune_commit "${owned}" side-pushed)"
  printf '%s\n' "${side}" >>"${known}"
  git -C "${owned}" checkout -q main
  printf 'edit\n' >>"${owned}/tracked.txt"

  # BOXP-705: a run-owned clone whose tag points into a remote-tracking ref of
  # a branch GitHub deleted; neither HEAD nor a local branch reaches it. Every
  # ref of a run-owned repository is kept, whatever its namespace.
  write_prune_ticket "${vault}" BOXP-705 "done" 2020-01-01
  tagged="${ws}/BOXP-705/${old}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${tagged}")"
  git clone -q "${source}" "${tagged}"
  git -C "${tagged}" remote set-url origin https://github.com/boxp/example.git
  git -C "${tagged}" checkout -q -b gone-705
  gone="$(prune_commit "${tagged}" gone-pushed)"
  printf '%s\n' "${gone}" >>"${known}"
  git -C "${tagged}" update-ref refs/remotes/origin/gone-705 "${gone}"
  prune_git -C "${tagged}" tag -a -m release v705 "${gone}"
  git -C "${tagged}" checkout -q main
  git -C "${tagged}" branch -q -D gone-705
  git -C "${tagged}" reflog expire --expire=all --all
  printf 'edit\n' >>"${tagged}/tracked.txt"

  # BOXP-706: a note next to the checkout is not archived -> held.
  write_prune_ticket "${vault}" BOXP-706 "done" 2020-01-01
  note="$(add_prune_run "${state}" "${source}" BOXP-706 "${old}")"
  printf 'edit\n' >>"${note}/tracked.txt"
  printf 'memo\n' >"${ws}/BOXP-706/${old}/notes.md"

  # BOXP-707: an ignored file that is not regenerable is not archived -> held.
  write_prune_ticket "${vault}" BOXP-707 "done" 2020-01-01
  junk="$(add_prune_run "${state}" "${source}" BOXP-707 "${old}")"
  printf 'edit\n' >>"${junk}/tracked.txt"
  printf 'node_modules/\nsecret.env\n' >"${junk}/.git-info-exclude"
  printf 'secret\n' >"${junk}/secret.env"
  git -C "${junk}" config core.excludesFile "${junk}/.git-info-exclude"

  # BOXP-708: one held clone and one clean run-owned clone whose only copy of
  # a deleted branch is a remote-tracking ref. The clean clone is archived too.
  write_prune_ticket "${vault}" BOXP-708 "done" 2020-01-01
  held708="${ws}/BOXP-708/${old}/ghq/github.com/boxp/example"
  clean708="${ws}/BOXP-708/${old}/ghq/github.com/boxp/other"
  mkdir -p "$(dirname "${held708}")"
  git clone -q "${source}" "${held708}"
  git -C "${held708}" remote set-url origin https://github.com/boxp/example.git
  printf 'edit\n' >>"${held708}/tracked.txt"
  git clone -q "${source}" "${clean708}"
  git -C "${clean708}" remote set-url origin https://github.com/boxp/example.git
  git -C "${clean708}" checkout -q -b gone-708
  gone708="$(prune_commit "${clean708}" gone-708)"
  printf '%s\n' "${gone708}" >>"${known}"
  git -C "${clean708}" update-ref refs/remotes/origin/gone-708 "${gone708}"
  git -C "${clean708}" checkout -q main
  git -C "${clean708}" branch -q -D gone-708
  git -C "${clean708}" reflog expire --expire=all --all

  # BOXP-709/710: worktrees of a shallow shared clone, as the shared checkouts
  # are. BOXP-709 has a local commit on the default branch -> archived and
  # restorable from GitHub. BOXP-710 sits on a depth-1 fetched tip whose
  # history is cut by the shallow boundary -> the bundle cannot be built, held.
  deep="${tmp}/deep"
  git init -q -b main "${deep}"
  prune_git -C "${deep}" commit -q --allow-empty -m d1
  cut_base="$(git -C "${deep}" rev-parse HEAD)"
  prune_git -C "${deep}" commit -q --allow-empty -m d2
  prune_git -C "${deep}" commit -q --allow-empty -m d3
  git -C "${deep}" rev-list main >>"${known}"
  git -C "${deep}" rev-list main >>"${default_shas}"
  git -C "${deep}" checkout -q -b cut-710 "${cut_base}"
  cut_tip="$(prune_commit "${deep}" cut-710-tip)"
  git -C "${deep}" checkout -q main
  shallow_src="${tmp}/shallow-src"
  git clone -q --depth 1 -b main "file://${deep}" "${shallow_src}"
  git -C "${shallow_src}" fetch -q --depth 1 origin cut-710:refs/remotes/origin/cut-710
  git -C "${shallow_src}" remote set-url origin https://github.com/boxp/example.git
  [[ "$(git -C "${shallow_src}" rev-parse --is-shallow-repository)" == true ]] || fail "fixture: shared clone must be shallow"
  write_prune_ticket "${vault}" BOXP-709 "done" 2020-01-01
  shallow709="$(add_prune_run "${state}" "${shallow_src}" BOXP-709 "${old}")"
  prune_commit "${shallow709}" shallow-local >/dev/null
  printf 'edit\n' >"${shallow709}/edit.txt"
  head709="$(git -C "${shallow709}" rev-parse HEAD)"
  write_prune_ticket "${vault}" BOXP-710 "done" 2020-01-01
  cut710="${ws}/BOXP-710/${old}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${cut710}")"
  git -C "${shallow_src}" worktree add -q -b "codex-task-board/BOXP-710-${old}" "${cut710}" "${cut_tip}"
  printf 'edit\n' >"${cut710}/edit.txt"

  # BOXP-711: a worktree of a shared clone that was full when the run started
  # and turned shallow later (fetch --depth 1 of a newer main). The run branch
  # keeps its full local history while origin/main's is cut, so counted
  # against origin/main alone it looks like hundreds of unpushed commits.
  # GitHub confirms its fork point is on main -> archived down to it.
  deep711="${tmp}/deep-711"
  git init -q -b main "${deep711}"
  prune_git -C "${deep711}" commit -q --allow-empty -m e0
  local i711
  for ((i711 = 1; i711 <= 205; i711++)); do
    git -C "${deep711}" update-ref refs/heads/main \
      "$(prune_git -C "${deep711}" commit-tree -p HEAD -m "e${i711}" "$(git -C "${deep711}" rev-parse 'HEAD^{tree}')")"
  done
  shared711="${tmp}/shared-711"
  git clone -q "file://${deep711}" "${shared711}"
  write_prune_ticket "${vault}" BOXP-711 "done" 2020-01-01
  run711="${ws}/BOXP-711/${old}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${run711}")"
  git -C "${shared711}" worktree add -q -b "codex-task-board/BOXP-711-${old}" "${run711}" HEAD
  prune_commit "${run711}" local-711 >/dev/null
  printf 'edit\n' >"${run711}/edit.txt"
  head711="$(git -C "${run711}" rev-parse HEAD)"
  # BOXP-712: same shared clone, but 150 local commits on top of the fork
  # point. Probing only at 2^k-1 jumps from 127 to 255 past the 200 limit;
  # the last ancestor within the limit must still be probed.
  write_prune_ticket "${vault}" BOXP-712 "done" 2020-01-01
  run712="${ws}/BOXP-712/${old}/ghq/github.com/boxp/example"
  mkdir -p "$(dirname "${run712}")"
  git -C "${shared711}" worktree add -q -b "codex-task-board/BOXP-712-${old}" "${run712}" HEAD
  for ((i711 = 1; i711 <= 150; i711++)); do
    git -C "${run712}" update-ref HEAD \
      "$(prune_git -C "${run712}" commit-tree -p HEAD -m "l${i711}" "$(git -C "${run712}" rev-parse 'HEAD^{tree}')")"
  done
  # Expired reflogs: no reflog entry at the fork point offers a shortcut.
  rm -f "$(git -C "${run712}" rev-parse --git-dir)/logs/HEAD" \
    "$(git -C "${run712}" rev-parse --git-common-dir)/logs/refs/heads/codex-task-board/BOXP-712-${old}"
  printf 'edit\n' >"${run712}/edit.txt"
  head712="$(git -C "${run712}" rev-parse HEAD)"
  prune_git -C "${deep711}" commit -q --allow-empty -m e206
  prune_git -C "${deep711}" commit -q --allow-empty -m e207
  git -C "${shared711}" fetch -q --depth 1 origin +main:refs/remotes/origin/main
  git -C "${shared711}" remote set-url origin https://github.com/boxp/example.git
  [[ "$(git -C "${shared711}" rev-parse --is-shallow-repository)" == true ]] || fail "fixture: shared clone must turn shallow"
  (($(git -C "${run711}" rev-list --count HEAD --not origin/main) > 200)) || fail "fixture: run must look far ahead of the cut main"
  git -C "${deep711}" rev-list main >>"${known}"
  git -C "${deep711}" rev-list main >>"${default_shas}"

  run() {
    PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" GH_FAKE_DEFAULT_SHAS="${default_shas}" CODEX_TASK_BOARD_PRUNE_PROC_ROOT="${tmp}/proc" \
      CODEX_TASK_BOARD_PRUNE_MOUNTINFO="${tmp}/mountinfo" CODEX_TASK_BOARD_SALVAGE_MAX_BYTES=100000 \
      run_prune "${vault}" "${state}"
  }

  # GitHub's default branch does not reach the bundle prerequisites (for
  # example a stale local origin/main after a force-push) -> held.
  : >"${tmp}/no-default-shas"
  default_shas="${tmp}/no-default-shas" run >"${out}" || fail "salvage off-default prune failed"
  assert_file_contains "${out}" "^salvage: held ${ws}/BOXP-701/${old} reason=salvage-boundary-not-on-default-branch sha=[0-9a-f]{40} checkout=ghq/github.com/boxp/example$"
  default_shas="${tmp}/default-shas"

  # Default (dry-run mode): verified and measured, nothing kept or deleted.
  run >"${out}" || fail "salvage dry-run prune failed"
  assert_file_contains "${out}" "^salvage: would-salvage ${ws}/BOXP-701/${old} bytes=[0-9]+$"
  assert_file_contains "${out}" "^salvage: held ${ws}/BOXP-702/${old} reason=salvage-too-large checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-701/${old} reason=uncommitted-changes checkout=ghq/github.com/boxp/example$"
  [[ -f "${co}/new.txt" ]] || fail "dry-run salvage must keep the run"
  [[ -z "$(find "${state}/salvage" -mindepth 1 -not -path "${state}/salvage/.tmp")" ]] || fail "dry-run salvage must not keep an archive"

  # Switched off in the config file: no attempt even with the env set to on.
  printf '{:salvage :off}\n' >"${state}/generated-reclaim.edn"
  CODEX_TASK_BOARD_SALVAGE_RECLAIM=on run >"${out}" || fail "salvage off prune failed"
  if grep -q '^salvage:' "${out}"; then fail "salvage must not run when switched off"; fi
  [[ -f "${co}/new.txt" ]] || fail "salvage off must keep the run"
  rm "${state}/generated-reclaim.edn"

  CODEX_TASK_BOARD_SALVAGE_RECLAIM=on run >"${out}" || fail "salvage on prune failed"
  assert_file_contains "${out}" "^salvage: salvaged ${ws}/BOXP-701/${old} bytes=[0-9]+$"
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-701/${old}$"
  [[ ! -e "${ws}/BOXP-701" ]] || fail "salvaged run must be deleted"
  [[ -f "${big}/big.bin" ]] || fail "run over the archive budget must remain"
  git -C "${source}" show-ref --verify -q "refs/heads/codex-task-board/BOXP-701-${old}" ||
    fail "branch with a local-only tip must remain"
  local archive
  archive="$(find "${state}/salvage/BOXP-701/${old}" -mindepth 1 -maxdepth 1 -type d)"
  [[ -f "${archive}/manifest.edn" ]] || fail "salvage manifest missing"
  assert_file_contains "${archive}/manifest.edn" ":head \"${head}\""
  assert_file_contains "${archive}/manifest.edn" ':sha256 "[0-9a-f]{64}"'
  [[ ! -e "${state}/salvage/.tmp" ]] || [[ -z "$(ls -A "${state}/salvage/.tmp")" ]] || fail "salvage scratch left behind"

  # Restore from what GitHub has (main only) plus the archive.
  gh="${tmp}/github"
  git clone -q --no-local --single-branch -b main "${source}" "${gh}"
  if git -C "${gh}" cat-file -e "${head}^{commit}" 2>/dev/null; then fail "fixture: github copy must lack the local commit"; fi
  restore="${tmp}/restore"
  git clone -q "${gh}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*'
  git -C "${restore}" checkout -q --detach "${head}"
  git -C "${restore}" apply --index "${archive}/0/staged.patch"
  git -C "${restore}" apply "${archive}/0/worktree.patch"
  tar -C "${restore}" -xf "${archive}/0/untracked.tar"
  diff -r --no-dereference -x .git "${tmp}/expected" "${restore}" || fail "restored checkout differs from the original"
  [[ -x "${restore}/run.sh" ]] || fail "executable bit lost"
  [[ "$(git -C "${restore}" diff --cached --name-only | sort | tr '\n' ' ')" == "deleted.txt tracked.txt " ]] ||
    fail "staged state not restored"

  # BOXP-703 restores from the default branch alone although its pushed
  # commit is not there.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-703/${old}$"
  if git -C "${gh}" cat-file -e "${pushed}^{commit}" 2>/dev/null; then fail "fixture: github clone must lack the pushed commit"; fi
  archive="$(find "${state}/salvage/BOXP-703/${old}" -mindepth 1 -maxdepth 1 -type d)"
  restore="${tmp}/restore-703"
  git clone -q "${gh}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "bundle must apply to a default-branch clone"
  git -C "${restore}" checkout -q --detach "${feature_head}"
  git -C "${restore}" apply "${archive}/0/worktree.patch"
  diff -r --no-dereference -x .git "${tmp}/expected-703" "${restore}" || fail "restored BOXP-703 checkout differs from the original"

  # BOXP-704 keeps the side branch tip, restorable from the default branch.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-704/${old}$"
  archive="$(find "${state}/salvage/BOXP-704/${old}" -mindepth 1 -maxdepth 1 -type d)"
  [[ -f "${archive}/0/commits.bundle" ]] || fail "side branch tip must be bundled"
  restore="${tmp}/restore-704"
  git clone -q "${gh}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "side bundle must apply to a default-branch clone"
  git -C "${restore}" cat-file -e "${side}^{commit}" || fail "side branch tip not restored"

  # BOXP-705 keeps the tag and its commit although only a remote-tracking ref
  # of a deleted branch reached it.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-705/${old}$"
  archive="$(find "${state}/salvage/BOXP-705/${old}" -mindepth 1 -maxdepth 1 -type d)"
  restore="${tmp}/restore-705"
  git clone -q "${gh}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "tag bundle must apply to a default-branch clone"
  [[ "$(git -C "${restore}" rev-parse "refs/salvage/refs/tags/v705^{commit}")" == "${gone}" ]] || fail "tag not restored"
  [[ "$(git -C "${restore}" rev-parse refs/salvage/refs/remotes/origin/gone-705)" == "${gone}" ]] ||
    fail "remote-tracking ref not restored"

  # BOXP-706 and BOXP-707 keep content the archive does not cover.
  assert_file_contains "${out}" "^salvage: held ${ws}/BOXP-706/${old} reason=outside-checkout path=notes.md$"
  [[ -f "${ws}/BOXP-706/${old}/notes.md" ]] || fail "note next to the checkout must remain"
  assert_file_contains "${out}" "^salvage: held ${ws}/BOXP-707/${old} reason=ignored-unknown path=secret.env checkout=ghq/github.com/boxp/example$"
  [[ -f "${junk}/secret.env" ]] || fail "unknown ignored file must remain"

  # BOXP-708 keeps the clean clone's remote-tracking ref of a deleted branch.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-708/${old}$"
  archive="$(find "${state}/salvage/BOXP-708/${old}" -mindepth 1 -maxdepth 1 -type d)"
  restore="${tmp}/restore-708"
  git clone -q "${gh}" "${restore}"
  local bundle708
  for bundle708 in "${archive}"/*/commits.bundle; do
    [[ -f "${bundle708}" ]] && git -C "${restore}" fetch -q "${bundle708}" 'refs/salvage/*:refs/salvage/*'
  done
  git -C "${restore}" cat-file -e "${gone708}^{commit}" 2>/dev/null ||
    fail "clean clone's deleted-branch commit must be archived"

  # BOXP-709 restores from a full clone of the default branch; BOXP-710 stays.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-709/${old}$"
  archive="$(find "${state}/salvage/BOXP-709/${old}" -mindepth 1 -maxdepth 1 -type d)"
  assert_file_contains "${archive}/manifest.edn" ":shallow true"
  restore="${tmp}/restore-709"
  git clone -q --single-branch -b main "${deep}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "shallow bundle must apply to a default-branch clone"
  git -C "${restore}" checkout -q --detach "${head709}"
  tar -C "${restore}" -xf "${archive}/0/untracked.tar"
  [[ -f "${restore}/shallow-local" && "$(cat "${restore}/edit.txt")" == edit ]] || fail "shallow checkout not restored"
  assert_file_contains "${out}" "^salvage: held ${ws}/BOXP-710/${old} reason=salvage-verify-failed bundle checkout=ghq/github.com/boxp/example$"
  [[ -f "${cut710}/edit.txt" ]] || fail "run cut by the shallow boundary must remain"

  # BOXP-711 restores from a full clone of the default branch: the bundle
  # stops at the fork point GitHub has, not at the cut main.
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-711/${old}$"
  archive="$(find "${state}/salvage/BOXP-711/${old}" -mindepth 1 -maxdepth 1 -type d)"
  restore="${tmp}/restore-711"
  git clone -q --single-branch -b main "${deep711}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "bundle down to the fork point must apply to a default-branch clone"
  git -C "${restore}" checkout -q --detach "${head711}"
  tar -C "${restore}" -xf "${archive}/0/untracked.tar"
  [[ -f "${restore}/local-711" && "$(cat "${restore}/edit.txt")" == edit ]] || fail "BOXP-711 checkout not restored"
  assert_file_contains "${out}" "^prune: delete ${ws}/BOXP-712/${old}$"
  archive="$(find "${state}/salvage/BOXP-712/${old}" -mindepth 1 -maxdepth 1 -type d)"
  restore="${tmp}/restore-712"
  git clone -q --single-branch -b main "${deep711}" "${restore}"
  git -C "${restore}" fetch -q "${archive}/0/commits.bundle" 'refs/salvage/*:refs/salvage/*' ||
    fail "BOXP-712 bundle must apply to a default-branch clone"
  [[ "$(git -C "${restore}" rev-list --count "${head712}" --not main)" == 150 ]] || fail "BOXP-712 local commits not restored"
}

# ---------------------------------------------------------------------------
# BOXP-826: the end-of-run handoff. Expected values come from the vault spec
# Projects/task-board-assignment-integrity/spec.md 「run 終了時の担当引き継ぎ」.

handoff_setup() {
  local vault="$1" id="$2"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: handoff]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
}

handoff_approve() {
  env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" \
    conditions add "$2" --vault "$1" --kind 承認 --text "引き継ぎ先: $3（残りは別モデルで）" --source hermes-agent --reply-id r1 >/dev/null
}

assert_ticket_card_rev_match() {
  local vault="$1" id="$2" rev
  rev="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/${id}.md")"
  [[ -n "${rev}" ]] || fail "${id}: no board_rev"
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*rev::${rev}"
}

start_count() {
  if [[ -e "$1" ]]; then grep -c "$2" "$1" || true; else echo 0; fi
}

# BOXP-822 type: the worker rewrites its own ticket's assignee during the run.
test_handoff_unapproved_change_blocks() {
  local tmp vault state bin id=BOXP-861
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  # The helper refuses inside the run (exit 4, nothing written); then the process edits the files by hand.
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="bb '${HELPER}' update ${id} --vault '${vault}' --assignee codex-sol >/dev/null 2>'${tmp}/helper-err'; echo \$? >'${tmp}/helper-exit'; sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; sed -i 's/assignee::codex\$/assignee::codex-sol/' '${vault}/Boards/Task Board.md'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  [[ "$(cat "${tmp}/helper-exit")" == 4 ]] || fail "helper did not refuse the own-ticket assignee change: $(cat "${tmp}/helper-exit")"
  assert_file_contains "${tmp}/helper-err" 'TASK_BOARD_HANDOFF: codex-sol'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked.*assignee::boxp"
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  assert_file_contains "${vault}/Tickets/${id}.md" 'rev を伴わない担当変更 codex → codex-sol'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'Ready継続'
  assert_ticket_card_rev_match "${vault}" "${id}"
  # Neither the old nor the new assignee starts.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'an unapproved assignee change started a run'
}

# BOXP-918 (spec 「担当の判断による別モデルへの引き継ぎ」 example 1 and 2): the
# worker's own handoff needs no Owner approval; the chain is limited to 2.
test_handoff_worker_decision() {
  local tmp vault state bin id=BOXP-862
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  printf '{"%s" {:count 3}}\n' "${id}" >"${state}/continuation-budget.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 得意分野: 残りは難しい設計判断\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::ready.*assignee::codex-sol"
  assert_file_contains "${vault}/Tickets/${id}.md" '引き継ぎ: codex → codex-sol（担当の判断、理由: 得意分野、連鎖 1/2）'
  assert_file_not_contains "${vault}/Tickets/${id}.md" '残りは難しい設計判断'
  assert_ticket_card_rev_match "${vault}" "${id}"
  assert_run_summary_contains "${state}" "${id}" ':handoff {:from "codex", :to "codex-sol"'
  # The budget is carried over, not reset by the change of assignee.
  assert_file_contains "${state}/continuation-budget.edn" ':count 4'
  # The new assignee starts once (the old one does not) and hands over again: chain 2/2.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex\nTASK_BOARD_HANDOFF_REASON: CI 修正だけ残る\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail "expected one start of the new assignee"
  assert_file_contains "${vault}/Tickets/${id}.md" "started from Ready with action implement using codex-sol"
  assert_file_contains "${vault}/Tickets/${id}.md" '引き継ぎ: codex-sol → codex（担当の判断、理由: 区分なし、連鎖 2/2）'
  assert_file_contains "${state}/continuation-budget.edn" ':count 5'
  # A third handoff exceeds the limit: Blocked / boxp, nobody starts.
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: もう一度\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-handoff-refused'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H5 移譲連鎖の上限'
  rm -f "${tmp}/starts"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick4" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'a refused handoff started a run'
  # Example 10: the Owner assigns again: the chain starts from 0.
  sed -i -e 's/^status: blocked$/status: ready/' -e 's/^assignee: boxp$/assignee: codex-full/' -e 's/^board_rev: .*/board_rev: owner-1/' "${vault}/Tickets/${id}.md"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: handoff]] #ticket status::ready assignee::codex-full rev::owner-1"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 本人の依頼: 本人の再割当て後\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick5" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '理由: 本人の依頼、連鎖 1/2）'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  # Spec (w): the Owner's approval in Conditions and an unresolved review finding
  # are still there when the receiver starts, and the gate keeps counting.
  id=BOXP-872
  make_fake_gh "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: handoff]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex boxp/example
  env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" \
    conditions add "${id}" --vault "${vault}" --kind 承認 --text "検証環境での再起動まで可" --source hermes-agent --reply-id r1 >/dev/null
  PATH="${bin}:$PATH" CODEX_FAKE_REVIEW_PRIOR_FROM_PROMPT=1 CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | src/a.clj:10 | nil deref on empty input' \
    CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick6" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" 'レビュー未解決所見 PR https://github.com/boxp/example/pull/123'
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick7" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  grep -A3 '^## Conditions' "${vault}/Tickets/${id}.md" >"${tmp}/conditions-before"
  grep '^conditions_seal:' "${vault}/Tickets/${id}.md" >"${tmp}/seal-before"
  PATH="${bin}:$PATH" CODEX_FAKE_PROMPT_LOG="${tmp}/prompt" CODEX_FAKE_HOOK="cp '${vault}/Tickets/${id}.md' '${tmp}/during.md'" \
    CODEX_FAKE_REVIEW_PRIOR_FROM_PROMPT=1 CODEX_FAKE_REVIEW_MESSAGE=$'CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | src/a.clj:10 | nil deref on empty input' \
    CODEX_FAKE_MESSAGE=$'Created PR: https://github.com/boxp/example/pull/123\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick8" 2>&1
  assert_file_contains "${tmp}/during.md" 'started from Ready with action implement using codex-sol'
  assert_file_contains "${tmp}/during.md" 'CD-01【承認】検証環境での再起動まで可'
  assert_file_contains "${tmp}/during.md" 'レビュー未解決所見 PR https://github.com/boxp/example/pull/123'
  assert_file_contains "${tmp}/during.md" '^assignee: codex-sol$'
  grep -A3 '^## Conditions' "${tmp}/during.md" | cmp - "${tmp}/conditions-before" || fail 'the handoff changed Conditions'
  grep '^conditions_seal:' "${tmp}/during.md" | cmp - "${tmp}/seal-before" || fail 'the handoff changed the Conditions seal'
  assert_file_contains "${tmp}/prompt" 'This run continues a handoff from codex \(reason: 利用枠, chain 1/2'
  assert_file_contains "${tmp}/prompt" 'CD-01【承認】検証環境での再起動まで可'
  assert_file_contains "${tmp}/prompt" 'nil deref on empty input'
  assert_file_contains "${vault}/Tickets/${id}.md" 'Retrying with Codex instruction 2/2'
  assert_file_contains "${state}/state.edn" ":agent \"codex-sol\".*:count 2"
}

# Examples 3 and 8: an Owner-named target restricts the handoff; done and a
# handoff do not go together. Neither A nor H gets the ticket.
test_handoff_refusals() {
  local tmp vault state bin id=BOXP-863
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  handoff_approve "${vault}" "${id}" codex-sol
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-mini\nTASK_BOARD_HANDOFF_REASON: 軽い作業\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H4 本人指定'
  id=BOXP-864
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 完了\nTASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H2 結果が gate 通過済みの continue'
  [[ "$(record_chain_count "${state}" "${id}")" == 0 ]] || fail 'a refused handoff was counted in the chain'
}

# Spec 条件と例外: a handoff write that stops halfway is finished with the same
# target and revision on the next lock; the start assignee is never written back.
test_handoff_partial_write() {
  local tmp vault state bin id=BOXP-865 rev
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  # The card is written, then the run fails; the exception path's retry fails too.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_POST_COMMIT_EXCEPTION=true CODEX_TASK_BOARD_TEST_FAIL_RESUME_TICKET_WRITE=true \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::ready.*assignee::codex-sol"
  assert_file_not_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  record_has_run "${state}" "${id}" || fail 'the planned handoff record was not kept'
  # The next lock finishes the same handoff and starts nobody in that tick.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'started while finishing the handoff'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: ready$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_ticket_card_rev_match "${vault}" "${id}"
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'expected one handoff note'
  ! record_has_run "${state}" "${id}" || fail 'the record was not removed'
  [[ "$(record_chain_count "${state}" "${id}")" == 1 ]] || fail 'the chain counted the handoff twice'
  # Then the new assignee starts once.
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail 'expected one start of the new assignee'
  assert_file_contains "${vault}/Tickets/${id}.md" "started from Ready with action implement using codex-sol"
  [[ "$(record_chain_count "${state}" "${id}")" == 0 ]] || fail 'done did not clear the chain'
}

test_handoff_direct_change_with_owner_approval() {
  local tmp vault state bin id=BOXP-864
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  handoff_approve "${vault}" "${id}" codex-sol
  # The ticket alone is rewritten during the run (the Owner in Obsidian, or anyone): approved target.
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::in-progress.*assignee::codex-sol"
  assert_file_contains "${vault}/Tickets/${id}.md" '引き継ぎ: codex → codex-sol（根拠 CD-01、票の担当の直接変更）'
  assert_ticket_card_rev_match "${vault}" "${id}"
  assert_run_summary_contains "${state}" "${id}" ':status :superseded'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail "expected one start of the new assignee"
  assert_file_contains "${vault}/Tickets/${id}.md" "with action implement using codex-sol"
}

# 1'': an Owner helper update arrived during the run, then the ticket alone was rewritten.
test_handoff_change_after_owner_update_blocks() {
  local tmp vault state bin id=BOXP-865
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  handoff_approve "${vault}" "${id}" codex-sol
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="env -u CODEX_TASK_BOARD_TICKET bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready --note 'owner lane change' >/dev/null; sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  assert_ticket_card_rev_match "${vault}" "${id}"
  # The Owner's helper update alone (same assignee) is still superseded as before.
  id=BOXP-866
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="env -u CODEX_TASK_BOARD_TICKET bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready --assignee codex-sol --note 'owner reassign' >/dev/null" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'newer assignment \(board_rev'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::ready.*assignee::codex-sol"
  # The same order with a runner exception after the agent exited (codex review
  # of arch#15920): the exception path compares the assignee as well and does
  # not end the run as superseded with the unapproved assignee.
  id=BOXP-868
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
    CODEX_FAKE_HOOK="env -u CODEX_TASK_BOARD_TICKET bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready --note 'owner lane change' >/dev/null; sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'newer assignment \(board_rev'
  assert_ticket_card_rev_match "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick4" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'an unapproved assignee started after a runner exception'
}

# Spec: 再開時の確認. A run that ended without its lifecycle commit left its start record.
test_handoff_resume_check_after_interruption() {
  local tmp vault state bin id=BOXP-867
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex-sol"
  write_ticket "${vault}" "${id}" in-progress codex-sol
  printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'the changed assignee started after the interruption'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" '中断した run の再開時確認'
  ! record_has_run "${state}" "${id}" || fail 'resume record not cleared'

  # With the Owner's approval the new assignee gets a new revision and starts once on the next tick.
  id=BOXP-868
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex-sol"
  write_ticket "${vault}" "${id}" in-progress codex-sol
  handoff_approve "${vault}" "${id}" codex-sol
  printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
  rm -f "${tmp}/starts"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'started in the tick that handed the ticket over'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Tickets/${id}.md" '再開時確認: 引き継ぎ: codex → codex-sol（根拠 CD-01'
  assert_ticket_card_rev_match "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail "expected one start after the resume handoff"

  # A normal run leaves no record behind.
  id=BOXP-869
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: normal]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick4" 2>&1
  ! record_has_run "${state}" "${id}" || fail 'a finished run left its start record'
}

# Spec: 再開時の確認 (codex review of arch#15920). The check runs for every card
# whose interrupted run left its record, also when the current assignee would
# not start a run (boxp, an invalid value): it ends Blocked / boxp with an
# event, never left in its lane. The record is removed only by a path that
# judged and wrote the assignment.
test_handoff_resume_check_without_candidate() {
  local tmp vault state bin id
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions"
  make_fake_codex "${bin}"
  for pair in BOXP-871:boxp BOXP-872:nobody-model; do
    id="${pair%%:*}"
    local who="${pair#*:}"
    write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::ready assignee::${who}"
    write_ticket "${vault}" "${id}" ready "${who}"
    printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick-${id}" 2>&1
    [[ ! -e "${tmp}/starts" ]] || fail "${id}: started after the interruption"
    assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
    assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
    assert_file_contains "${vault}/Tickets/${id}.md" '中断した run の再開時確認'
    assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked"
    assert_ticket_card_rev_match "${vault}" "${id}"
    ! record_has_run "${state}" "${id}" || fail "${id}: resume record not cleared"
    ls "${state}"/outbox/pending/"${id}"-*-blocked.edn >/dev/null 2>&1 || fail "${id}: no Owner event for the resume block"
  done

  # A run whose lifecycle failed before the assignment judgement keeps its record.
  id=BOXP-873
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: keep]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="chmod a-w '${vault}/Tickets/${id}.md' '${vault}/Tickets' '${vault}/Boards/Task Board.md' '${vault}/Boards'" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick-keep" 2>&1 || true
  chmod u+w "${vault}/Tickets" "${vault}/Tickets/${id}.md" "${vault}/Boards" "${vault}/Boards/Task Board.md"
  record_has_run "${state}" "${id}" || fail 'a run that could not write its assignment judgement cleared its record'
}

# BOXP-826 (codex review of arch#15920): a run whose start assignment record
# cannot be saved must not start, so an interruption cannot skip the resume check.
test_handoff_start_record_write_failure() {
  local tmp vault state bin id=BOXP-874
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_fake_codex "${bin}"
  # A regular file where the record directory belongs: every record write fails.
  : >"${state}/transitions"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: record]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'started a run without a durable start assignment record'
  assert_file_contains "${tmp}/tick" "not starting ${id}: could not save the run assignment"
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex$'
  ! grep -q "started from" "${vault}/Tickets/${id}.md" || fail 'start transition written without a start record'
  [[ ! -e "${state}/locks/${id}.lock" ]] || fail 'lock left behind after the refused start'
  # Once the record can be written the ticket starts normally.
  rm -f "${state}/transitions"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: continue
TASK_BOARD_REVIEW_PR: none' run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ -s "${tmp}/starts" ]] || fail 'did not start once the record could be saved'

  # An unreadable record of an earlier run is not treated as absent.
  id=BOXP-875
  rm -f "${tmp}/starts"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: unreadable]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
  printf '{:run {:run-id' >"$(transition_record "${state}" "${id}")"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'started a run over an unreadable start assignment record'
  assert_file_contains "${tmp}/tick3" "not starting ${id}: the start assignment record of an earlier run cannot be read"
  [[ -e "$(transition_record "${state}" "${id}")" ]] || fail 'unreadable record removed'
  ! grep -q "started from" "${vault}/Tickets/${id}.md" || fail 'start transition written over an unreadable record'
}

# BOXP-826 (codex review of arch#15920): when the Notes or the event write of a
# resume Blocked transition fails, the card and ticket keep their revision and
# the record stays, so the next tick repeats the transition with one Note and
# one Owner event instead of dropping the record as superseded.
test_handoff_resume_block_write_failure() {
  local tmp vault state bin id hook
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions"
  make_fake_codex "${bin}"
  for pair in BOXP-876:CODEX_TASK_BOARD_TEST_FAIL_BLOCKER_NOTE BOXP-877:CODEX_TASK_BOARD_TEST_FAIL_RESUME_EVENT; do
    id="${pair%%:*}"
    hook="${pair#*:}"
    write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::ready assignee::boxp"
    write_ticket "${vault}" "${id}" ready boxp
    printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
    (
      export "${hook}=true"
      PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick-${id}" 2>&1
    )
    record_has_run "${state}" "${id}" || fail "${id}: record removed after a failed ${hook} write"
    ! grep -q '^status: blocked$' "${vault}/Tickets/${id}.md" || fail "${id}: ticket Blocked without its ${hook} write"
    ! grep -q "${id}:.*status::blocked" "${vault}/Boards/Task Board.md" || fail "${id}: card Blocked without its ${hook} write"
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2-${id}" 2>&1
    [[ ! -e "${tmp}/starts" ]] || fail "${id}: started after the interruption"
    assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
    assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked"
    assert_ticket_card_rev_match "${vault}" "${id}"
    [[ "$(grep -c "transition-id=${id}/20260101T000000Z/resume;" "${vault}/Tickets/${id}.md")" == 1 ]] ||
      fail "${id}: expected exactly one resume Blocked note"
    [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
      fail "${id}: expected exactly one Owner event for the resume block"
    ! record_has_run "${state}" "${id}" || fail "${id}: resume record not cleared"
  done
}

# BOXP-826 (codex review of arch#15920): a resume transition that wrote the card
# but failed before the ticket keeps its record with the planned revision, so
# the next tick finishes the same transition instead of reading the new card
# revision as an external update and dropping the record.
test_handoff_resume_partial_write() {
  local tmp vault state bin id
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions"
  make_fake_codex "${bin}"
  for id in BOXP-878 BOXP-879; do
    write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex-sol"
    write_ticket "${vault}" "${id}" in-progress codex-sol
    [[ "${id}" == BOXP-879 ]] && handoff_approve "${vault}" "${id}" codex-sol
    printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
    rm -f "${tmp}/starts"
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_TASK_BOARD_TEST_FAIL_RESUME_TICKET_WRITE=true \
      run_tick "${vault}" "${state}" env >"${tmp}/tick1-${id}" 2>&1
    [[ ! -e "${tmp}/starts" ]] || fail "${id}: started after a partial resume transition"
    record_has_run "${state}" "${id}" || fail "${id}: record removed after a partial resume transition"
    assert_file_contains "${vault}/Tickets/${id}.md" '^status: in-progress$'
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2-${id}" 2>&1
    [[ ! -e "${tmp}/starts" ]] || fail "${id}: started in the tick that finished the resume transition"
    ! record_has_run "${state}" "${id}" || fail "${id}: resume record not cleared"
    assert_ticket_card_rev_match "${vault}" "${id}"
    if [[ "${id}" == BOXP-878 ]]; then
      assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
      assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
      assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked assignee::boxp"
      [[ "$(grep -c "transition-id=${id}/20260101T000000Z/resume;" "${vault}/Tickets/${id}.md")" == 1 ]] ||
        fail "${id}: expected exactly one resume Blocked note"
      [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
        fail "${id}: expected exactly one Owner event for the resume block"
    else
      assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
      assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::codex-sol"
      [[ "$(grep -c '再開時確認: 引き継ぎ: codex → codex-sol' "${vault}/Tickets/${id}.md")" == 1 ]] ||
        fail "${id}: expected exactly one resume handoff note"
      PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
      [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail "${id}: expected one start after the resume handoff"
    fi
  done
}

# BOXP-826 (codex review of arch#15920): a resume transition stopped after the
# card write is not finished over an Owner update made in between: the newer
# revision is the Owner's instruction, so the planned values are dropped and
# the record is judged again (superseded by the consistent Owner update).
test_handoff_resume_apply_after_owner_update() {
  local tmp vault state bin id=BOXP-880
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex-sol"
  write_ticket "${vault}" "${id}" in-progress codex-sol
  printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_TASK_BOARD_TEST_FAIL_RESUME_TICKET_WRITE=true \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  record_has_run "${state}" "${id}" || fail 'record removed after a partial resume transition'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked"
  # The Owner reassigns through the helper before the next tick.
  env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${HELPER}" update "${id}" --vault "${vault}" \
    --status ready --assignee codex >/dev/null
  assert_ticket_card_rev_match "${vault}" "${id}"
  local owner_rev
  owner_rev="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/${id}.md")"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  ! grep -q '^assignee: boxp$' "${vault}/Tickets/${id}.md" || fail 'the planned Blocked transition overwrote the Owner update'
  assert_file_not_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::boxp"
  # BOXP-950 (spec T4): that tick finishes the record without writing over
  # the Owner's update and starts nothing; the next tick starts the Owner's worker.
  [[ ! -e "${tmp}/starts" ]] || fail 'started in the tick that finished the record'
  ! record_has_run "${state}" "${id}" || fail 'the record was not finished'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail 'the Owner-assigned worker did not start once'
  assert_file_contains "${vault}/Tickets/${id}.md" 'with action [a-z-]* using codex\.'
  [[ -n "${owner_rev}" ]] || fail 'helper wrote no revision'
}

# BOXP-826 (codex review of arch#15920): with events enabled, an event module
# that cannot be loaded is a failed notification for the resume Blocked
# transition, so the record and the card stay until the event can be written.
test_handoff_resume_event_module_unavailable() {
  local tmp vault state bin id=BOXP-881 broken
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  broken="${tmp}/runner"
  mkdir -p "${bin}" "${state}/transitions" "${broken}"
  make_fake_codex "${bin}"
  cp "${ROOT_DIR}"/docker/codex-workspace/task-board/*.bb "${broken}/"
  cp -R "${ROOT_DIR}/docker/codex-workspace/task-board/runner" "${broken}/"
  printf '(ns task-board-events)\n(this is not valid\n' >"${broken}/task_board_events.bb"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::ready assignee::boxp"
  write_ticket "${vault}" "${id}" ready boxp
  printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil}}\n' >"$(transition_record "${state}" "${id}")"
  (
    RUNNER="${broken}/task_board_runner.bb"
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  )
  record_has_run "${state}" "${id}" || fail 'record removed although the event module could not be loaded'
  ! grep -q '^status: blocked$' "${vault}/Tickets/${id}.md" || fail 'ticket Blocked without its Owner event'
  ! grep -q "${id}:.*status::blocked" "${vault}/Boards/Task Board.md" || fail 'card Blocked without its Owner event'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'started after the interruption'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
    fail 'expected exactly one Owner event for the resume block'
  ! record_has_run "${state}" "${id}" || fail 'resume record not cleared'
}

# BOXP-826 (codex review of arch#15920): when the Blocked write for an
# unapproved assignee change fails at the end of a run (normal or exception
# path), the start assignee is not written back to the ticket. The Blocked
# transition is planned into the start record and finished, now or on the next
# tick, so neither the old nor the new assignee starts.
# codex review of arch#15920: the worker helper (dotfiles) is not yet guarded,
# so the worker itself can write a new revision with another assignee. That
# revision alone is not taken as the Owner: only an Owner-named target starts.
test_handoff_unguarded_worker_helper() {
  local tmp vault state bin id=BOXP-886 unguarded
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  unguarded="${tmp}/unguarded-task-board.bb"
  # A helper without the refusal: renamed, and called as it would run without it.
  sed "s/refuse-own-handoff!/legacy-helper-noop!/g" "${HELPER}" >"${unguarded}"
  handoff_setup "${vault}" "${id}"
  # The worker calls the unguarded helper on its own ticket: a new rev with codex-sol.
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_WORKER_HELPERS="${unguarded}" \
    CODEX_FAKE_HOOK="env -u CODEX_TASK_BOARD_TICKET bb '${unguarded}' update ${id} --vault '${vault}' --assignee codex-sol --note self >/dev/null" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  assert_file_contains "${vault}/Tickets/${id}.md" '自票の担当変更の拒否が無い'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'newer assignment \(board_rev'
  assert_ticket_card_rev_match "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_WORKER_HELPERS="${unguarded}" CODEX_FAKE_START_LOG="${tmp}/starts" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'a self-written revision started the new assignee'
  # The same kind of update naming an Owner-approved target is accepted: superseded.
  id=BOXP-887
  handoff_setup "${vault}" "${id}"
  handoff_approve "${vault}" "${id}" codex-sol
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_WORKER_HELPERS="${unguarded}" \
    CODEX_FAKE_HOOK="env -u CODEX_TASK_BOARD_TICKET bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready --assignee codex-sol --note 'owner reassign' >/dev/null" \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'newer assignment \(board_rev'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::ready.*assignee::codex-sol"
}

test_handoff_end_block_write_failure() {
  local tmp vault state bin id hook
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  for id in BOXP-882 BOXP-883 BOXP-884; do
    handoff_setup "${vault}" "${id}"
    rm -f "${tmp}/starts"
    if [[ "${id}" == BOXP-882 ]]; then
      hook="sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; sed -i 's/assignee::codex\$/assignee::codex-sol/' '${vault}/Boards/Task Board.md'"
      PATH="${bin}:$PATH" CODEX_FAKE_HOOK="${hook}" CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true \
        CODEX_TASK_BOARD_TEST_FAIL_RESUME_TICKET_WRITE=true \
        CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1-${id}" 2>&1
      record_has_run "${state}" "${id}" || fail "${id}: start record removed after a failed Blocked write"
    elif [[ "${id}" == BOXP-884 ]]; then
      # Rev-less change on the exception path (no newer revision).
      hook="sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; sed -i 's/assignee::codex\$/assignee::codex-sol/' '${vault}/Boards/Task Board.md'"
      PATH="${bin}:$PATH" CODEX_FAKE_HOOK="${hook}" CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true \
        CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
        CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1-${id}" 2>&1
    else
      hook="env -u CODEX_TASK_BOARD_TICKET bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready --note 'owner lane change' >/dev/null; sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'"
      PATH="${bin}:$PATH" CODEX_FAKE_HOOK="${hook}" CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE=true \
        CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
        CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1-${id}" 2>&1
    fi
    ! grep -q '^assignee: codex$' "${vault}/Tickets/${id}.md" || fail "${id}: the start assignee was written back after a failed Blocked write"
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2-${id}" 2>&1
    PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3-${id}" 2>&1
    [[ ! -e "${tmp}/starts" ]] || fail "${id}: a worker started after an unapproved assignee change"
    assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
    assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
    assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked.*assignee::boxp"
    assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
    assert_ticket_card_rev_match "${vault}" "${id}"
    ! record_has_run "${state}" "${id}" || fail "${id}: start record not cleared"
    [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
      fail "${id}: expected exactly one Owner event for the Blocked transition"
  done
}

# codex review of arch#16000 (eighth round): the exception path saves its
# Blocked transition before the card write too. A process stop right after the
# card write is finished by the next lock with the same revision.
test_handoff_exception_block_stop_after_card() {
  local tmp vault state bin id=BOXP-889 hook
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  hook="sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; sed -i 's/assignee::codex\$/assignee::codex-sol/' '${vault}/Boards/Task Board.md'"
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="${hook}" CODEX_TASK_BOARD_TEST_HALT_AFTER_BLOCKED_CARD=true \
    CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1 || true
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked"
  ! grep -q '^status: blocked$' "${vault}/Tickets/${id}.md" || fail 'the process stop did not happen between the card and the ticket'
  grep -q ':apply' "$(transition_record "${state}" "${id}")" || fail 'the Blocked transition was not planned before the card write'
  # The stopped process left its lock behind: age it past the stale bound.
  sed -i -E 's/:heartbeat-at "[^"]*"/:heartbeat-at "2000-01-01T00:00:00Z"/' "${state}/locks/${id}.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'a worker started after the stopped Blocked write'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  assert_ticket_card_rev_match "${vault}" "${id}"
  ! record_has_run "${state}" "${id}" || fail 'start record not cleared'
  [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
    fail 'expected exactly one Owner event for the Blocked transition'
}

# codex review of arch#16000 (eighth round): the Owner event of a refused
# handoff is part of its Blocked transition. An enabled outbox whose module
# cannot be loaded keeps the plan; the next lock records the event once.
test_handoff_refused_block_event_unavailable() {
  local tmp vault state bin id=BOXP-890 broken
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  broken="${tmp}/runner"
  mkdir -p "${bin}" "${state}" "${broken}"
  make_fake_codex "${bin}"
  cp "${ROOT_DIR}"/docker/codex-workspace/task-board/*.bb "${broken}/"
  cp -R "${ROOT_DIR}/docker/codex-workspace/task-board/runner" "${broken}/"
  printf '(ns task-board-events)\n(this is not valid\n' >"${broken}/task_board_events.bb"
  handoff_setup "${vault}" "${id}"
  (
    RUNNER="${broken}/task_board_runner.bb"
    PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠\nTASK_BOARD_RESULT: done' \
      run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  )
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H2 結果が gate 通過済みの continue'
  record_has_run "${state}" "${id}" || fail 'the plan was removed although the Owner event was not recorded'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'a worker started after the refused handoff'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_ticket_card_rev_match "${vault}" "${id}"
  [[ "$(grep -c 'H2 結果が gate 通過済みの continue' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'the refusal reason was written twice'
  [[ "$(find "${state}/outbox/pending" -name "${id}-*-blocked.edn" 2>/dev/null | wc -l)" == 1 ]] ||
    fail 'expected exactly one Owner event for the refused handoff'
  ! record_has_run "${state}" "${id}" || fail 'start record not cleared'
}

# codex review of arch#16000 (ninth round), spec (aa): a refused handoff whose
# Blocked plan could not be saved on the normal end keeps its refusal on the
# exception path: the plan is saved there before the card, and the reason and
# category are those of the refusal (not an internal error).
test_handoff_refusal_carried_to_exception_path() {
  local tmp vault state bin id=BOXP-891 run_dir
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_END_BLOCK_PLAN=1 \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠\nTASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1 || true
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  [[ "$(grep -c 'H2 結果が gate 通過済みの continue' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'the refusal reason was not kept once'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-handoff-refused'
  assert_ticket_card_rev_match "${vault}" "${id}"
  run_dir="$(find "${state}/runs/${id}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
  assert_file_contains "${run_dir}/summary.edn" ':blocker-category "assignment-handoff-refused"'
  ! record_has_run "${state}" "${id}" || fail 'start record not cleared'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'a worker started after the refused handoff'
}

# codex review of arch#16000 (tenth round), spec (ab): when no Blocked plan of
# a refused handoff can be saved at all (normal end and exception path), the
# next lock's resume check judges again with the run's own HANDOFF lines read
# from its final message (H2 not met), so the refusal is restored and the start
# assignee is not started again.
test_handoff_refusal_restored_on_resume() {
  local tmp vault state bin id=BOXP-892 run_dir
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_END_BLOCK_PLAN=3 \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠\nTASK_BOARD_RESULT: done' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1 || true
  record_has_run "${state}" "${id}" || fail 'start record not kept after the failed plans'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'the start assignee started again after the refused handoff'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-handoff-refused'
  [[ "$(grep -c 'H2 結果が gate 通過済みの continue' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'the refusal reason was not restored once'
  run_dir="$(find "${state}/runs/${id}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
  assert_file_contains "${run_dir}/summary.edn" ':blocker-category "assignment-handoff-refused"'
  assert_ticket_card_rev_match "${vault}" "${id}"
  ! record_has_run "${state}" "${id}" || fail 'start record not cleared'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail 'a worker started after the restored refusal'
}

# codex review of arch#16000 (eleventh round), spec (ad)-(af): the resume and
# exception paths do not read an unknown state as "nothing".
test_handoff_resume_fail_closed_round11() {
  local tmp vault state bin id=BOXP-893 run=20260101T000000Z
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  # (ad) The final message cannot be read on the exception path: nothing is
  # written (no internal-error Blocked), the start record stays, and the resume
  # check does not start a worker until it can be read.
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION=true CODEX_TASK_BOARD_TEST_FAIL_HANDOFF_REREAD=true \
    CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1 || true
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: in-progress$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex$'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'Blocked transition recorded'
  record_has_run "${state}" "${id}" || fail '(ad) start record not kept'
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_FAIL_HANDOFF_REREAD=true CODEX_FAKE_START_LOG="${tmp}/starts" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail '(ad) a worker started while the final message cannot be read'
  record_has_run "${state}" "${id}" || fail '(ad) start record not kept by the resume check'

  # (ae) A rev-less card while the ticket alone carries a newer revision: wait.
  id=BOXP-894
  mkdir -p "${state}/transitions"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex"
  write_ticket "${vault}" "${id}" in-progress codex
  sed -i 's/^closed:$/closed:\nboard_rev: rnew/' "${vault}/Tickets/${id}.md"
  printf '{:run {:run-id "%s" :agent "codex" :start-rev "rold"}}\n' "${run}" >"$(transition_record "${state}" "${id}")"
  rm -f "${tmp}/starts"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ ! -e "${tmp}/starts" ]] || fail '(ae) started before both sides of the newer revision arrived'
  record_has_run "${state}" "${id}" || fail '(ae) start record not kept'
  assert_file_contains "${tmp}/tick3" 'revisions differ'

  # An approved direct change resumed after a run held with done: the change is
  # recorded, but releasing the hold stays with BOXP-847 D3 (the Owner moves the
  # card to Done or asks again from Ready); the held run is not superseded and
  # nobody starts while the card stays In Progress (BOXP-941 review, spec (af)).
  id=BOXP-895
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: resume]] #ticket status::in-progress assignee::codex-sol"
  write_ticket "${vault}" "${id}" in-progress codex-sol
  handoff_approve "${vault}" "${id}" codex-sol
  printf '{:run {:run-id "%s" :agent "codex" :start-rev nil}}\n' "${run}" >"$(transition_record "${state}" "${id}")"
  mkdir -p "${state}/runs/${id}/${run}"
  printf '{:ticket "%s" :run-id "%s" :status :interrupted :result "done" :agent "codex"}\n' "${id}" "${run}" >"${state}/runs/${id}/${run}/summary.edn"
  printf 'TASK_BOARD_RESULT: done\n' >"${state}/runs/${id}/${run}/last-message.md"
  rm -f "${tmp}/starts"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" run_tick "${vault}" "${state}" env >"${tmp}/tick4" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '再開時確認: 引き継ぎ: codex → codex-sol（根拠 CD-01'
  assert_file_contains "${state}/runs/${id}/${run}/summary.edn" ':status :interrupted'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" CODEX_FAKE_MESSAGE='TASK_BOARD_RESULT: done' run_tick "${vault}" "${state}" env >"${tmp}/tick5" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail '(af) a worker started while a run held with done stays In Progress (D3)'
}

# codex review of arch#16000 (P1): the regressions of the worker's handoff path.
test_handoff_review_regressions() {
  local tmp vault state bin id=BOXP-866
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}"
  make_fake_codex "${bin}"
  # H2: a final message without `TASK_BOARD_RESULT: continue` is not a gated continue.
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 枠切れ\nTASK_BOARD_REVIEW_PR: none' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H2 結果が gate 通過済みの continue'
  # H2 reads the marker before normalization: the retired `review` spelling
  # carries no handoff (codex review of arch#16000).
  id=BOXP-870
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: review' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1b" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H2 結果が gate 通過済みの continue'
  # The PR gate retry history stays with the ticket across a handoff, and the
  # handoff record is one Notes bullet that starts with its marker.
  id=BOXP-867
  handoff_setup "${vault}" "${id}"
  printf '{:pr-gate-retries {"%s" {"fp-1" {:count 1 :gate "ci"}}}}\n' "${id}" >"${state}/state.edn"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE=$'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${state}/state.edn" "\"${id}\" \\{\"fp-1\""
  [[ "$(grep -c "^- [^:]*: 移譲記録: ticket=${id}; " "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'the handoff record is not one bullet that starts with its marker'
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'expected one handoff note'
  # The helper refuses a lane update of the run's ticket whose assignee was
  # already changed by hand (it would copy it onto the card with a new rev).
  id=BOXP-868
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready >/dev/null 2>'${tmp}/helper-err'; echo \$? >'${tmp}/helper-exit'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(cat "${tmp}/helper-exit")" == 4 ]] || fail "helper did not refuse the lane update after a hand edit: $(cat "${tmp}/helper-exit")"
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'category=assignment-unapproved'
  # The card carries no assignee:: (an older card): the helper still refuses
  # any lane update of the run's own ticket, since it would write a new rev
  # (codex review of arch#16000). A note-only update is still allowed.
  id=BOXP-871
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: handoff]] #ticket status::in-progress"
  write_ticket "${vault}" "${id}" in-progress codex
  PATH="${bin}:$PATH" CODEX_FAKE_HOOK="bb '${HELPER}' update ${id} --vault '${vault}' --note 'progress' >/dev/null 2>'${tmp}/note-err'; echo \$? >'${tmp}/note-exit'; sed -i -E 's/ assignee::[^ ]+//' '${vault}/Boards/Task Board.md'; sed -i 's/^assignee: codex\$/assignee: codex-sol/' '${vault}/Tickets/${id}.md'; bb '${HELPER}' update ${id} --vault '${vault}' --lane Ready >/dev/null 2>'${tmp}/helper-err-871'; echo \$? >'${tmp}/helper-exit-871'" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' run_tick "${vault}" "${state}" env >"${tmp}/tick4" 2>&1
  [[ "$(cat "${tmp}/note-exit")" == 0 ]] || fail "helper refused a note-only update: $(cat "${tmp}/note-err")"
  [[ "$(cat "${tmp}/helper-exit-871")" == 4 ]] || fail "helper did not refuse the lane update of a card without assignee: $(cat "${tmp}/helper-exit-871")"
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
}
# ---------------------------------------------------------------------------
# BOXP-950: the single transition record (spec 「遷移記録の一本化」 T1-T8).
# Expected values come from the spec examples, not from the implementation.

transition_record() { printf '%s/transitions/%s.edn' "$1" "$2"; }

# True while the record of the ticket still holds a start record (:run).
record_has_run() {
  local f
  f="$(transition_record "$1" "$2")"
  [[ -e "${f}" ]] && bb -e "(System/exit (if (:run (clojure.edn/read-string (slurp \"${f}\"))) 0 1))" 2>/dev/null
}

# Number of chain entries that count toward H5 (row-3 entries do not).
record_chain_count() {
  local f
  f="$(transition_record "$1" "$2")"
  if [[ -e "${f}" ]]; then
    bb -e "(println (count (remove :direct? (get-in (clojure.edn/read-string (slurp \"${f}\")) [:chain :entries]))))"
  else
    echo 0
  fi
}

handoff_message() { printf 'TASK_BOARD_HANDOFF: %s\nTASK_BOARD_HANDOFF_REASON: 利用枠: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' "$1"; }

# Stop a tick right after a durable write: right after the first write labelled
# $4 that follows the last write labelled $3, or right after that $3 write when
# $4 is '*' (the process ends before the next write). The write order
# is traced on a copy of the vault and state first, so the stop does not
# depend on a fixed write number. The caller's environment applies to both.
tick_halt_after() {
  local vault="$1" state="$2" first="$3" then="$4" probe n rc
  probe="$(mktemp -d)"
  cp -a "${vault}" "${probe}/vault"
  mkdir -p "${state}"
  cp -a "${state}" "${probe}/state"
  CODEX_TASK_BOARD_TEST_HALT_TRACE="${probe}/trace" run_tick "${probe}/vault" "${probe}/state" env >"${probe}/log" 2>&1 || true
  n="$(awk -v a="${first}" -v b="${then}" '{l[NR] = substr($0, index($0, " ") + 1); if (index(l[NR], a) == 1) last = NR}
    END {if (!last) exit; if (b == "*") {print last + 1; exit}
         for (i = last + 1; i <= NR; i++) if (index(l[i], b) == 1) {print i + 1; exit}}' "${probe}/trace")"
  rm -rf "${probe}"
  [[ -n "${n}" ]] || fail "no write '${then}' after '${first}' in the traced tick"
  rc=0
  CODEX_TASK_BOARD_TEST_HALT_AT_WRITE="${n}" run_tick "${vault}" "${state}" env >/dev/null 2>&1 || rc=$?
  ((rc == 137)) || fail "the tick did not stop before write ${n} (exit ${rc})"
}

owner_helper() { env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${HELPER}" "$@" >/dev/null; }

# Example 2 (T3): once the record holds the handoff, a 引き継ぎ不可 added during
# the stop is a later instruction: the handoff is finished, not replaced.
test_transition_committed_handoff_survives_forbid() {
  local tmp vault state bin id=BOXP-951
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE="$(handoff_message codex-sol)" tick_halt_after "${vault}" "${state}" 'vault Task' '*'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::codex-sol"
  env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" \
    conditions add "${id}" --vault "${vault}" --kind 制約 --text '引き継ぎ不可' --source hermes-agent >/dev/null
  sleep 1
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${tmp}/starts" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: ready$'
  assert_ticket_card_rev_match "${vault}" "${id}"
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'Blocked transition recorded'
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'expected one handoff record'
  ! record_has_run "${state}" "${id}" || fail 'the start record was not removed'
  [[ "$(record_chain_count "${state}" "${id}")" == 1 ]] || fail 'the committed handoff is not in the chain'
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail 'the handoff target did not start once'
  assert_file_contains "${vault}/Tickets/${id}.md" 'with action [a-z-]* using codex-sol\.'
}

# Example 3 (T4, T5): the Owner changes only the lane after the handoff was
# written; the committed handoff stays in the chain, so the limit holds.
test_transition_lane_change_after_commit_keeps_chain() {
  local tmp vault state bin id=BOXP-952 rev
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_FAKE_MESSAGE="$(handoff_message codex-sol)" \
    tick_halt_after "${vault}" "${state}" 'event' '*'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  rev="$(sed -n 's/^board_rev: //p' "${vault}/Tickets/${id}.md")"
  owner_helper update "${id}" --vault "${vault}" --lane "In Progress"
  [[ "$(sed -n 's/^board_rev: //p' "${vault}/Tickets/${id}.md")" != "${rev}" ]] || fail 'the Owner update wrote no new revision'
  sleep 1
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE="$(handoff_message codex)" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE="$(handoff_message codex)" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" 'with action [a-z-]* using codex-sol\.'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Tickets/${id}.md" 'H5 移譲連鎖の上限'
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" == 1 ]] || fail 'a second handoff passed the limit'
}

# Example 4 (T6): Done written, stop before the record is finished, the Owner
# reopens the ticket for the same assignee (Done hands it to boxp, so the
# Owner names codex-sol again, the last handoff target): the chain starts from 0.
test_transition_done_clears_chain_after_stop() {
  local tmp vault state bin id=BOXP-953
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_FAKE_MESSAGE="$(handoff_message codex-sol)" \
    run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex-sol$'
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_FAKE_MESSAGE=$'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: done' \
    tick_halt_after "${vault}" "${state}" 'vault Task' "vault ${id}.md"
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: done$'
  owner_helper update "${id}" --vault "${vault}" --lane Ready --assignee codex-sol
  sleep 1
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE="$(handoff_message codex)" run_tick "${vault}" "${state}" env >"${tmp}/tick2" 2>&1
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_HANDOFF_LIMIT=1 CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE="$(handoff_message codex)" run_tick "${vault}" "${state}" env >"${tmp}/tick3" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail 'the reopened ticket did not start once'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'H5 移譲連鎖の上限'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex$'
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" == 2 ]] || fail 'the first handoff after the reopen was not made'
}

# Example 4b (T4): a newer revision lands on both sides between the card write
# and the ticket write without making the assignees agree (the card keeps the
# planned target, the ticket the start assignee); nobody starts: Blocked.
test_transition_split_after_owner_update_blocks() {
  local tmp vault state bin id=BOXP-954
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE="$(handoff_message codex-sol)" tick_halt_after "${vault}" "${state}" 'vault Task' '*'
  sed -i -e '/^board_rev:/d' -e 's/^assignee: codex$/assignee: codex\nboard_rev: rsplit/' "${vault}/Tickets/${id}.md"
  sed -i "/${id}:/s/rev::[^ ]*/rev::rsplit/" "${vault}/Boards/Task Board.md"
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::codex-sol.*rev::rsplit"
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: codex$'
  sleep 1
  for k in 2 3; do
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${tmp}/starts" \
      CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/tick${k}" 2>&1
  done
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'an assignee started although card and ticket disagreed'
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*status::blocked.*assignee::boxp"
}

# Example 5 (T7): while the record holds a start record, the ticket assignee is
# not projected onto the card (no run lock needed): a ticket-only edit after
# the Owner's revision is judged by the resume check (Blocked), never started.
test_transition_no_projection_while_record() {
  local tmp vault state bin id=BOXP-955
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${state}/transitions" "${state}/assignee-observations"
  make_fake_codex "${bin}"
  write_board "${vault}" "- [ ] [[Tickets/${id}|${id}: projection]] #ticket status::ready assignee::codex-sol rev::rnew"
  write_ticket "${vault}" "${id}" ready codex
  sed -i 's/^assignee: codex$/assignee: codex-mini\nboard_rev: rnew/' "${vault}/Tickets/${id}.md"
  printf '{:revs ["rnew" "rnew"] :ticket "codex-sol" :card "codex-sol"}\n' >"${state}/assignee-observations/${id}.edn"
  printf '{:run {:run-id "20260101T000000Z" :agent "codex" :start-rev "rold" :helper-guarded? true}}\n' >"$(transition_record "${state}" "${id}")"
  PATH="${bin}:$PATH" CODEX_FAKE_START_LOG="${tmp}/starts" \
    CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/tick1" 2>&1
  [[ "$(start_count "${tmp}/starts" "${id}")" == 0 ]] || fail 'the hand-edited assignee started'
  assert_file_not_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::codex-mini"
  assert_file_contains "${vault}/Tickets/${id}.md" '^status: blocked$'
  assert_file_contains "${vault}/Tickets/${id}.md" '^assignee: boxp$'
}

# T4 (Owner wins): the Owner's helper update lands after the card write of a
# committed handoff. The card and the ticket disagree, so the helper refuses a
# lane change without --assignee (it would copy the ticket's assignee as the
# Owner's; codex review of arch#16048) and writes nothing. The Owner names the
# assignee; that new revision is the Owner's: it starts once and the planned
# target never does.
test_transition_owner_update_after_card_write_wins() {
  local tmp vault state bin id=BOXP-956
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  mkdir -p "${bin}"
  make_fake_codex "${bin}"
  handoff_setup "${vault}" "${id}"
  PATH="${bin}:$PATH" CODEX_FAKE_MESSAGE="$(handoff_message codex-sol)" tick_halt_after "${vault}" "${state}" 'vault Task' '*'
  ! owner_helper update "${id}" --vault "${vault}" --lane Ready 2>/dev/null || fail 'the helper copied a disagreeing assignee'
  assert_file_contains "${vault}/Boards/Task Board.md" "${id}:.*assignee::codex-sol"
  owner_helper update "${id}" --vault "${vault}" --lane Ready --assignee codex
  assert_ticket_card_rev_match "${vault}" "${id}"
  sleep 1
  for k in 2 3; do
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${tmp}/starts" \
      CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${vault}" "${state}" env >"${tmp}/tick${k}" 2>&1
  done
  [[ "$(start_count "${tmp}/starts" "${id}")" == 1 ]] || fail "expected one start of the Owner's assignee"
  assert_file_contains "${vault}/Tickets/${id}.md" 'with action [a-z-]* using codex\.'
  assert_file_not_contains "${vault}/Tickets/${id}.md" 'using codex-sol\.'
  ! record_has_run "${state}" "${id}" || fail 'the start record was not removed'
}

# Example 8 (T6, BOXP-960 A'-1): a required item added right after the Done
# reached the card and the ticket turns the Done into the held result in one
# write of the record. Wherever the end stops after that write, the resume
# check finishes the held result (Ready with the run's assignee); it never ends
# as Done / boxp with the record gone.
done_hold_tick() {
  local d="$1" id="$2" bin="$3"
  shift 3
  mkdir -p "${d}/rdv"
  (
    for _ in $(seq 1 300); do
      [[ -e "${d}/rdv/moved" ]] && break
      sleep 0.1
    done
    if [[ -e "${d}/rdv/moved" ]]; then
      env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET bb "${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb" \
        add "${id}" --vault "${d}/vault" --required --text late --source test >/dev/null
    fi
    touch "${d}/rdv/continue"
  ) &
  local adder=$! rc=0
  PATH="${bin}:$PATH" CODEX_TASK_BOARD_TEST_TODO_RECHECK_DIR="${d}/rdv" run_tick "${d}/vault" "${d}/state" env "$@" >"${d}/log" 2>&1 || rc=$?
  wait "${adder}"
  return "${rc}"
}

test_transition_done_hold_survives_stop() {
  local tmp bin id=BOXP-958 probe first total n d rc
  tmp="$(mktemp -d)"
  bin="${tmp}/bin"
  mkdir -p "${bin}" "${tmp}/base/state"
  make_fake_codex "${bin}"
  write_board "${tmp}/base/vault" "- [ ] [[Tickets/${id}|${id}: test]] #ticket status::in-progress assignee::codex"
  write_ticket "${tmp}/base/vault" "${id}" in-progress codex
  probe="${tmp}/probe"
  cp -a "${tmp}/base" "${probe}"
  done_hold_tick "${probe}" "${id}" "${bin}" CODEX_TASK_BOARD_TEST_HALT_TRACE="${probe}/trace" || fail 'the traced tick failed'
  assert_file_contains "${probe}/vault/Tickets/${id}.md" '^status: ready$'
  # The first record write after the Done reached the card is the hold.
  first="$(awk '{l = substr($0, index($0, " ") + 1)} l == "vault Task Board.md" {m = 1} m && l == "transition-record" {print NR; exit}' "${probe}/trace")"
  total="$(wc -l <"${probe}/trace")"
  [[ -n "${first}" ]] || fail 'no record write after the Done move'
  for ((n = first + 1; n <= total; n++)); do
    d="${tmp}/at${n}"
    cp -a "${tmp}/base" "${d}"
    rc=0
    done_hold_tick "${d}" "${id}" "${bin}" CODEX_TASK_BOARD_TEST_HALT_AT_WRITE="${n}" || rc=$?
    ((rc == 137)) || fail "the tick did not stop before write ${n} (exit ${rc})"
    sleep 1
    PATH="${bin}:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 CODEX_FAKE_START_LOG="${d}/starts" \
      CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' run_tick "${d}/vault" "${d}/state" env >"${d}/tick2" 2>&1
    assert_file_not_contains "${d}/vault/Tickets/${id}.md" '^status: done$'
    assert_file_not_contains "${d}/vault/Boards/Task Board.md" "${id}:.*status::done"
    if [[ "$(start_count "${d}/starts" "${id}")" == 0 ]]; then
      assert_file_contains "${d}/vault/Tickets/${id}.md" '^status: ready$'
      assert_file_contains "${d}/vault/Tickets/${id}.md" '^assignee: codex$'
    else
      assert_file_contains "${d}/vault/Tickets/${id}.md" 'with action [a-z-]* using codex\.'
    fi
    ! record_has_run "${d}/state" "${id}" || fail "stop before write ${n}: the start record was left"
  done
}

# BOXP-1135 (spec codex-workspace-cleanup §3): a run held because a commit is
# missing on GitHub is still held, and the hold reason names the class of the
# checkout. Expected classes come from the spec table, not the implementation.
test_prune_hold_class() {
  local tmp vault state bin source known out old ws co clone metrics base shared
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  bin="${tmp}/bin"
  source="${tmp}/source"
  known="${tmp}/known-shas"
  out="${tmp}/prune.out"
  old="20200101T000000Z-00000000-0000-0000-0000-000000000000"
  ws="${state}/workspaces"
  metrics="${state}/metrics/workspace-capacity.edn"
  mkdir -p "${bin}" "${state}/locks"
  : >"${known}"
  make_fake_gh "${bin}"
  make_prune_source_repo "${source}"
  base="$(git -C "${source}" rev-parse HEAD)"
  printf '%s\n' "${base}" >>"${known}"
  # GitHub's default branch: one commit with the files a and b.
  printf 'shared-a\n' >"${source}/a"
  printf 'shared-b\n' >"${source}/b"
  git -C "${source}" add a b
  prune_git -C "${source}" commit -q -m default-tip
  shared="$(git -C "${source}" rev-parse HEAD)"
  printf '%s\n' "${shared}" >>"${known}"
  git -C "${source}" update-ref refs/remotes/origin/main "${shared}"
  git -C "${source}" reset -q --hard "${base}"
  write_board "${vault}" ""

  # BOXP-1201: clone under the run's tmp/ with a local-only commit -> fixture.
  write_prune_ticket "${vault}" BOXP-1201 "done" 2020-01-01
  clone="${ws}/BOXP-1201/${old}/tmp/fixture"
  mkdir -p "$(dirname "${clone}")"
  git clone -q "${source}" "${clone}"
  git -C "${clone}" remote set-url origin https://github.com/boxp/example.git
  prune_commit "${clone}" fixture >/dev/null

  # BOXP-1202: origin repository does not exist on GitHub (404) -> fixture.
  write_prune_ticket "${vault}" BOXP-1202 "done" 2020-01-01
  clone="${ws}/BOXP-1202/${old}/clone"
  mkdir -p "$(dirname "${clone}")"
  git clone -q "${source}" "${clone}"
  git -C "${clone}" remote set-url origin https://github.com/boxp/missing-fixture.git
  prune_commit "${clone}" fixture >/dev/null

  # BOXP-1203: same files as GitHub's default branch tip, only the message
  # rewritten -> U1.
  write_prune_ticket "${vault}" BOXP-1203 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-1203 "${old}")"
  git -C "${co}" reset -q --hard "${shared}"
  prune_git -C "${co}" commit -q --amend -m rewritten

  # BOXP-1204: adds a, which is on GitHub's default branch tip with the same
  # content, but not b -> U2.
  write_prune_ticket "${vault}" BOXP-1204 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-1204 "${old}")"
  printf 'shared-a\n' >"${co}/a"
  git -C "${co}" add a
  prune_git -C "${co}" commit -q -m only-a

  # BOXP-1205: adds content found nowhere on GitHub -> U3.
  write_prune_ticket "${vault}" BOXP-1205 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-1205 "${old}")"
  prune_commit "${co}" unique >/dev/null

  # BOXP-1206: a U2 commit with a U3 commit on top -> the heavier, U3.
  write_prune_ticket "${vault}" BOXP-1206 "done" 2020-01-01
  co="$(add_prune_run "${state}" "${source}" BOXP-1206 "${old}")"
  printf 'shared-a\n' >"${co}/a"
  git -C "${co}" add a
  prune_git -C "${co}" commit -q -m only-a
  prune_commit "${co}" unique-on-top >/dev/null

  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" run_prune "${vault}" "${state}" >"${out}" ||
    fail "prune-workspaces failed"
  local sha='sha=[0-9a-f]{40}'
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1201/${old} reason=commit-not-on-github ${sha} class=fixture checkout=tmp/fixture$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1202/${old} reason=commit-not-on-github ${sha} class=fixture checkout=clone$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1203/${old} reason=commit-not-on-github ${sha} class=U1 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1204/${old} reason=commit-not-on-github ${sha} class=U2 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1205/${old} reason=commit-not-on-github ${sha} class=U3 checkout=ghq/github.com/boxp/example$"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1206/${old} reason=commit-not-on-github ${sha} class=U3 checkout=ghq/github.com/boxp/example$"
  for ticket in BOXP-1201 BOXP-1202 BOXP-1203 BOXP-1204 BOXP-1205 BOXP-1206; do
    [[ -d "${ws}/${ticket}/${old}" ]] || fail "class is a record only: ${ticket} must stay"
  done
  grep -qF ':hold-class "U1"' <<<"$(grep -F ':event :prune-run' "${metrics}" | grep -F '"BOXP-1203"')" ||
    fail "expected the BOXP-1203 prune-run metric to carry :hold-class U1"
  grep -qF ':held-by-class {"U1" 1, "U2" 1, "U3" 2, "fixture" 2}' <<<"$(grep -F ':event :prune-summary' "${metrics}")" ||
    fail "expected the prune summary to count holds by class"
  grep -qE ':held-bytes-by-class \{"U1" [0-9]+, "U2" [0-9]+, "U3" [0-9]+, "fixture" [0-9]+\}' <<<"$(grep -F ':event :prune-summary' "${metrics}")" ||
    fail "expected the prune summary to sum held bytes by class"

  # With no GitHub lookups left the U classes become unknown; a tmp/ fixture
  # needs no lookup. Every run is still held.
  PATH="${bin}:$PATH" GH_FAKE_KNOWN_SHAS="${known}" CODEX_TASK_BOARD_HOLD_CLASS_MAX_LOOKUPS=0 \
    run_prune "${vault}" "${state}" >"${out}" || fail "prune-workspaces with no lookups failed"
  assert_file_contains "${out}" "^prune: hold ${ws}/BOXP-1201/${old} reason=commit-not-on-github ${sha} class=fixture checkout=tmp/fixture$"
  for ticket in BOXP-1203 BOXP-1204 BOXP-1205 BOXP-1206; do
    assert_file_contains "${out}" "^prune: hold ${ws}/${ticket}/${old} reason=commit-not-on-github ${sha} class=unknown checkout=ghq/github.com/boxp/example$"
    [[ -d "${ws}/${ticket}/${old}" ]] || fail "unknown class must keep ${ticket}"
  done
}

# Every invocation is recorded in the checked-in baseline. Each CI shard runs a
# deterministic subset in its own job, so vaults, processes and locks are isolated.
mapfile -t cases <"${ROOT_DIR}/tests/codex-workspace/task-board-runner-cases.txt"
if [[ -n "${TASK_BOARD_TEST_ONLY:-}" ]]; then
  read -r -a cases <<<"${TASK_BOARD_TEST_ONLY}"
fi
shard="${TASK_BOARD_TEST_SHARD:-0}"
shards="${TASK_BOARD_TEST_SHARDS:-1}"
if ! [[ "${shards}" =~ ^[1-9][0-9]*$ && "${shard}" =~ ^[0-9]+$ ]] || ((shard >= shards)); then
  echo 'invalid shard' >&2
  exit 1
fi
for i in "${!cases[@]}"; do
  ((i % shards == shard)) || continue
  t="${cases[$i]}"
  declare -F "${t}" >/dev/null || {
    echo "unknown case: ${t}" >&2
    exit 1
  }
  start=${SECONDS}
  "${t}"
  echo "CASE ${t} $((SECONDS - start))s"
done
# BOXP-344: isolated shared-GPU evaluation state machine; no model/network.
if [[ "${shard}" == 0 && -z "${TASK_BOARD_TEST_ONLY:-}" ]]; then
  start=${SECONDS}
  python3 -B -m unittest discover -s "${ROOT_DIR}/tests/qwen-eval" -v
  echo "CASE qwen-eval $((SECONDS - start))s"
fi
echo "task-board-runner shard ${shard}/${shards} passed"
