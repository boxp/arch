#!/usr/bin/env bash
# BOXP-918 / BOXP-941 review: stop-position sweep of the handoff transitions.
# Manual (not a CI case): for each transition, stop the tick right before its
# N-th durable write (CODEX_TASK_BOARD_TEST_HALT_AT_WRITE), apply one Owner
# operation while it is stopped, run three more ticks and check four
# properties written from the spec, not from the implementation:
#   P1 no assignee without an approval or a handoff starts (a hand edit never does)
#   P2 afterwards someone started, or the card is Blocked / boxp (no silent stop)
#   P3 the chain never counts more than the default limit 2
#   P4 the handoff Notes record and the Blocked record appear at most once
#   P5 (BOXP-950 T6) a Done that reached the ticket ends the chain once the record is finished
#   P6 (BOXP-950 T3) a recorded handoff is never also refused (no taking back)
# Usage: task-board-handoff-halt-sweep.sh [transition ...] (handoff refused direct done)
# Prints one line per failing combination and a summary; exit 1 on any failure.
set -uo pipefail

SWEEP_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# Reuse the helpers of the runner black-box test without running its cases.
# shellcheck disable=SC1090
source <(sed '/^# Every invocation is recorded in the checked-in baseline/,$d' "${SWEEP_ROOT}/tests/codex-workspace/task-board-runner-test.sh")
set +e
ROOT_DIR="${SWEEP_ROOT}"
export RUNNER="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_runner.bb"
HELPER="${ROOT_DIR}/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
export TASK_BOARD_DELEGATION_HELPER="${ROOT_DIR}/docker/codex-workspace/task-board/delegate.py"
export CODEX_TASK_BOARD_WORKER_HELPERS="${HELPER}"
export CODEX_TASK_BOARD_DELEGATION_MODE=required
export CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION=off

TODOS="${ROOT_DIR}/docker/codex-workspace/task-board/task_board_todos.bb"
id=BOXP-990
ops=(none reassign forbid approve handedit lane)
transitions=("$@")
[[ ${#transitions[@]} -gt 0 ]] || transitions=(handoff refused direct "done")
failures=0
combos=0

fakes_only() {
  local a
  for a in codex claude; do
    [[ "$(PATH="$1:$PATH" command -v "${a}")" == "$1/${a}" ]] || {
      echo "refusing: ${a} is not the fake in $1" >&2
      exit 3
    }
  done
}

owner() { env -u CODEX_TASK_BOARD_RUN_ID -u CODEX_TASK_BOARD_TICKET "$@"; }

setup() {
  local tr="$1" vault="$2" state="$3"
  handoff_setup "${vault}" "${id}"
  mkdir -p "${state}/transitions"
  case "${tr}" in
    refused)
      # Chain at the limit: the worker's handoff is refused by H5 (Blocked / boxp).
      printf '{:chain {:entries [{:from "claude-opus" :to "codex-sol" :run "r0"} {:from "codex-sol" :to "codex" :run "r1"}] :basis-ids []}}\n' \
        >"${state}/transitions/${id}.edn"
      ;;
    done)
      # One handoff before (claude-opus -> codex): the Done must end the chain.
      printf '{:chain {:entries [{:from "claude-opus" :to "codex" :run "r0"}] :basis-ids []}}\n' >"${state}/transitions/${id}.edn"
      ;;
    direct) handoff_approve "${vault}" "${id}" codex-sol ;;
  esac
}

worker_message() {
  case "$1" in
    direct) printf 'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' ;;
    done) printf 'TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: done' ;;
    *) printf 'TASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠: 枠切れ\nTASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue' ;;
  esac
}

worker_hook() {
  local tr="$1" vault="$2"
  [[ "${tr}" == direct ]] || return 0
  # Table row 3: the worker edits its own ticket's assignee (approved target).
  printf "sed -i 's/^assignee: codex\$/assignee: codex-sol/' '%s/Tickets/%s.md'" "${vault}" "${id}"
}

owner_op() {
  local op="$1" vault="$2"
  case "${op}" in
    reassign) owner bb "${HELPER}" update "${id}" --vault "${vault}" --assignee claude-fable >/dev/null 2>&1 ;;
    forbid) owner bb "${TODOS}" conditions add "${id}" --vault "${vault}" --kind 制約 --text '引き継ぎ不可' --source hermes-agent >/dev/null 2>&1 ;;
    approve) owner bb "${TODOS}" conditions add "${id}" --vault "${vault}" --kind 承認 --text '引き継ぎ先: codex-sol（追加）' --source hermes-agent --reply-id r9 >/dev/null 2>&1 ;;
    handedit) sed -i 's/^assignee: .*/assignee: claude-fable/' "${vault}/Tickets/${id}.md" ;;
    # The Owner moves only the lane (the helper keeps the assignee, new revision).
    lane)
      if grep -q "${id}:.*status::ready" "${vault}/Boards/Task Board.md"; then
        owner bb "${HELPER}" update "${id}" --vault "${vault}" --lane 'In Progress' >/dev/null 2>&1
      else
        owner bb "${HELPER}" update "${id}" --vault "${vault}" --lane Ready >/dev/null 2>&1
      fi
      ;;
  esac
}

started_agents() { grep -o 'started from [A-Za-z]* with action [a-z-]* using [A-Za-z0-9._-]*' "$1/Tickets/${id}.md" | awk '{sub(/\.$/, "", $NF); print $NF}'; }

check() {
  local tr="$1" n="$2" op="$3" vault="$4" state="$5" snap_assignee="$6" label="$7" in_run="$8" committed="$9"
  local why=() before after a chain card
  before="$(cat "${state}/.starts-before")"
  after="$(started_agents "${vault}" | wc -l)"
  # P1: starts after the stop.
  while read -r a; do
    case "${a}" in
      codex) ;; # the original assignee (its run may not have finished)
      codex-sol)
        if [[ "${tr}" == refused ]]; then why+=("P1 refused target codex-sol started"); fi
        if [[ "${op}" == reassign ]]; then why+=("P1 codex-sol started over the Owner's reassignment"); fi
        # BOXP-950 (T3): a handoff committed before the stop is finished; the
        # 引き継ぎ不可 added during the stop applies to later handoffs only.
        if [[ "${op}" == forbid && "${snap_assignee}" != codex-sol && "${committed}" != yes ]]; then why+=("P1 codex-sol started after 引き継ぎ不可 (not committed at the stop)"); fi
        ;;
      claude-fable)
        # A hand edit with no run in flight (its start record already removed) is
        # the Owner's Obsidian edit (BOXP-826 spec, row 1): it may start.
        [[ "${op}" == reassign || ("${op}" == handedit && "${in_run}" == no) ]] ||
          why+=("P1 claude-fable started without the Owner (op ${op})")
        ;;
      *) why+=("P1 unexpected start ${a}") ;;
    esac
  done < <(started_agents "${vault}" | tail -n "+$((before + 1))")
  # P2: someone started after the stop, or Blocked / boxp. Two outcomes that
  # leave the next step to the Owner with a record are not silent either:
  # - the card is assigned to boxp (e.g. the Owner moved a Blocked / Done card
  #   back to Ready themselves; the runner never starts boxp);
  # - BOXP-847 D3: the stopped run had returned its result but its transition
  #   was not finished, the card is still In Progress and its Notes carry the
  #   hold of that very run (the Owner moves it to Done or Ready).
  card="$(grep "${id}:" "${vault}/Boards/Task Board.md")"
  if ((after == before)) && ! grep -qE '^status: (blocked|done)$' "${vault}/Tickets/${id}.md" &&
    ! grep -q '^assignee: boxp$' "${vault}/Tickets/${id}.md" &&
    ! { grep -q '^status: in-progress$' "${vault}/Tickets/${id}.md" && [[ -n "${label}" ]] &&
      grep -qF "結果返却済みの保留: run ${label} " "${vault}/Tickets/${id}.md"; }; then
    why+=("P2 silent stop: $(sed -n 's/^\(status\|assignee\): //p' "${vault}/Tickets/${id}.md" | tr '\n' ' ')card=[${card##*#ticket }]")
  fi
  if grep -q '^status: blocked$' "${vault}/Tickets/${id}.md" && ! grep -q '^assignee: boxp$' "${vault}/Tickets/${id}.md"; then
    why+=("P2 Blocked without boxp")
  fi
  # P3: the chain.
  chain="$(record_chain_count "${state}" "${id}" 2>/dev/null)"
  [[ -z "${chain}" || "${chain}" -le 2 ]] || why+=("P3 chain ${chain}")
  # P5: a Done that reached the ticket and a finished record leave no chain.
  if [[ "${tr}" == "done" ]] && grep -q '^status: done$' "${vault}/Tickets/${id}.md" && ! record_has_run "${state}" "${id}"; then
    [[ "${chain}" == 0 ]] || why+=("P5 chain ${chain} left after Done")
  fi
  # P6: a recorded handoff is not also refused.
  if grep -q '移譲記録: ticket=' "${vault}/Tickets/${id}.md" && grep -q 'category=assignment-handoff-refused' "${vault}/Tickets/${id}.md"; then
    why+=("P6 handoff recorded and refused")
  fi
  # P4: once each.
  [[ "$(grep -c '移譲記録: ticket=' "${vault}/Tickets/${id}.md")" -le 1 ]] || why+=("P4 handoff record twice")
  [[ "$(grep -c "Blocked transition recorded: ticket=${id}; run=${label}" "${vault}/Tickets/${id}.md")" -le 1 ]] || why+=("P4 Blocked record twice")
  if ((${#why[@]})); then
    failures=$((failures + 1))
    printf 'FAIL %s N=%s op=%s: %s\n' "${tr}" "${n}" "${op}" "$(
      IFS='; '
      echo "${why[*]}"
    )"
    return 1
  fi
}

run_combo() {
  local tr="$1" n="$2" op="$3" tmp vault state label snap k in_run halt_rc failed=0
  tmp="$(mktemp -d)"
  vault="${tmp}/vault"
  state="${tmp}/state"
  mkdir -p "${tmp}/bin"
  make_fake_codex "${tmp}/bin"
  # Never the real claude CLI: claude-* assignees (the reassignment) run this fake.
  make_fake_claude "${tmp}/bin"
  export CODEX_TASK_BOARD_CLAUDE_BIN="${tmp}/bin/claude"
  fakes_only "${tmp}/bin"
  setup "${tr}" "${vault}" "${state}"
  PATH="${tmp}/bin:$PATH" CODEX_TASK_BOARD_TEST_HALT_AT_WRITE="${n}" CODEX_FAKE_HOOK="$(worker_hook "${tr}" "${vault}")" \
    CODEX_FAKE_MESSAGE="$(worker_message "${tr}")" run_tick "${vault}" "${state}" env >"${tmp}/halt" 2>&1
  halt_rc=$?
  # The stop must really happen (the runner halts with 137); otherwise the
  # combination is unverified and must not count as passing.
  if ((halt_rc != 137)); then
    printf 'FAIL %s N=%s op=%s: halt tick exited %s, not the stop (137)\n' "${tr}" "${n}" "${op}" "${halt_rc}"
    failed=1
  fi
  label="$(find "${state}/runs/${id}" -mindepth 1 -maxdepth 1 -printf '%f\n' 2>/dev/null | head -1)"
  started_agents "${vault}" | wc -l >"${state}/.starts-before"
  in_run="$(record_has_run "${state}" "${id}" && echo yes || echo no)"
  committed="$(
    f="${state}/transitions/${id}.edn"
    [[ -e "${f}" ]] && bb -e "(println (if (= :handoff (get-in (clojure.edn/read-string (slurp \"${f}\")) [:apply :kind])) \"yes\" \"no\"))" 2>/dev/null || echo no
  )"
  snap="$({ grep -q "assignee::codex-sol" "${vault}/Boards/Task Board.md" && grep -q '^assignee: codex-sol$' "${vault}/Tickets/${id}.md" && echo codex-sol; } || echo other)"
  owner_op "${op}" "${vault}"
  for k in 1 2 3; do
    sleep 1
    PATH="${tmp}/bin:$PATH" CODEX_TASK_BOARD_LOCK_STALE_SECONDS=0 \
      CODEX_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' \
      CLAUDE_FAKE_MESSAGE=$'TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision' \
      run_tick "${vault}" "${state}" env >"${tmp}/tick${k}" 2>&1
  done
  check "${tr}" "${n}" "${op}" "${vault}" "${state}" "${snap}" "${label}" "${in_run}" "${committed}" || failed=1
  if ((failed)) && [[ -n "${KEEP_FAILED:-}" ]]; then
    echo "  kept ${tmp}"
  else
    rm -rf "${tmp}"
  fi
  return "${failed}"
}

# Internal entry for one combination (used by the parallel driver below).
if [[ "${1:-}" == --combo ]]; then
  # A child that aborts (e.g. exit 3 from fakes_only) also counts as failing.
  (run_combo "$2" "$3" "$4")
  rc=$?
  ((rc == 0)) && exit 0
  ((rc == 1)) || printf 'FAIL %s N=%s op=%s: combination aborted (exit %s)\n' "$2" "$3" "$4" "${rc}"
  exit 1
fi

jobs_max="${SWEEP_JOBS:-4}"
for tr in "${transitions[@]}"; do
  # Count the writes of the transition's tick once.
  tmp="$(mktemp -d)"
  mkdir -p "${tmp}/bin"
  make_fake_codex "${tmp}/bin"
  # Never the real claude CLI: claude-* assignees (the reassignment) run this fake.
  make_fake_claude "${tmp}/bin"
  export CODEX_TASK_BOARD_CLAUDE_BIN="${tmp}/bin/claude"
  fakes_only "${tmp}/bin"
  setup "${tr}" "${tmp}/vault" "${tmp}/state"
  PATH="${tmp}/bin:$PATH" CODEX_TASK_BOARD_TEST_HALT_TRACE="${tmp}/trace" CODEX_FAKE_HOOK="$(worker_hook "${tr}" "${tmp}/vault")" \
    CODEX_FAKE_MESSAGE="$(worker_message "${tr}")" run_tick "${tmp}/vault" "${tmp}/state" env >"${tmp}/log" 2>&1
  [[ -s "${tmp}/trace" ]] || {
    tail -20 "${tmp}/log"
    exit 2
  }
  total="$(wc -l <"${tmp}/trace")"
  echo "transition ${tr}: ${total} writes ($(awk '{print $2"-"$3}' "${tmp}/trace" | tr '\n' ' '))"
  rm -rf "${tmp}"
  for ((n = 1; n <= total; n++)); do
    for op in "${ops[@]}"; do
      printf '%s %s %s\n' "${tr}" "${n}" "${op}"
    done
  done >>"${SWEEP_LIST:=$(mktemp)}"
done
combos="$(wc -l <"${SWEEP_LIST}")"
[[ -z "${SWEEP_COUNT_ONLY:-}" ]] || exit 0
results="$(xargs -P "${jobs_max}" -L 1 "${BASH_SOURCE[0]}" --combo <"${SWEEP_LIST}")"
xargs_rc=$?
rm -f "${SWEEP_LIST}"
[[ -z "${results}" ]] || printf '%s\n' "${results}"
failures="$(grep -c '^FAIL' <<<"${results}")"
# xargs exits non-zero when any child failed or was killed: never report 0 then.
if ((xargs_rc != 0 && failures == 0)); then
  echo "FAIL xargs exited ${xargs_rc} with no FAIL line"
  failures=1
fi
echo "sweep: ${combos} combinations, ${failures} failing"
((failures == 0))
