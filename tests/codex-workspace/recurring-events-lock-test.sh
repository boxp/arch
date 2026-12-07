#!/usr/bin/env bash
# BOXP-1107: recurring_events.bb apply の競合回避。
# 期待値は vault の Projects/recurring-events/spec.md (現行仕様) の「例」の表から取る。
# 実プロセスで lock を持たせて確かめる。任意の割り込み順は網羅しない。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RUNNER="${ROOT_DIR}/docker/codex-workspace/recurring-events/recurring_events.bb"

fail() {
  echo "error: $*" >&2
  exit 1
}

tmp="$(mktemp -d)"
holder_pid=""
cleanup() {
  [[ -n "${holder_pid}" ]] && kill "${holder_pid}" 2>/dev/null || true
  rm -rf "${tmp}"
}
trap cleanup EXIT

# lock を Java の FileChannel.lock (runner / helper と同じ fcntl lock) で持ち、
# marker を書いてから SECS 秒待ち、ACTION を lock の中で行ってから放す。
holder="${tmp}/holder.bb"
cat >"${holder}" <<'HOLDER'
(require '[babashka.fs :as fs] '[clojure.string :as str])
(import '[java.io RandomAccessFile])
(let [[lock-path marker secs action vault] *command-line-args*]
  (fs/create-dirs (fs/parent lock-path))
  (with-open [raf (RandomAccessFile. lock-path "rw")
              ch (.getChannel raf)]
    (let [_l (.lock ch)]
      (spit marker "held")
      (Thread/sleep (* 1000 (Long/parseLong secs)))
      (case action
        "create-ticket"
        (let [board (str vault "/Boards/Task Board.md")]
          (spit (str vault "/Tickets/BOXP-50.md") "---\nid: BOXP-50\n---\n")
          (spit board (str/replace (slurp board) "## Ready\n"
                                   "## Ready\n\n- [ ] [[Tickets/BOXP-50|BOXP-50: Runner ticket]] #ticket status::ready priority::medium\n")))
        "record-state"
        (spit (str vault "/Infrastructure/Recurring Events/state.edn")
              (pr-str {:version 1
                       :created-occurrences {"weekly-audit:2030-01-07"
                                             {:event-id "weekly-audit"
                                              :scheduled-date "2030-01-07"
                                              :created-ticket "BOXP-77"}}}))
        "none" nil))))
HOLDER

make_vault() {
  local vault="$1"
  mkdir -p "${vault}/Infrastructure/Recurring Events/Events" "${vault}/Tickets" "${vault}/Boards"
  cat >"${vault}/Boards/Task Board.md" <<'BOARD'
# Task Board

## Backlog

## Ready

## In Progress

## Done
BOARD
  printf -- '---\nid: BOXP-3\n---\n' >"${vault}/Tickets/BOXP-3.md"
  printf '{:version 1 :created-occurrences {}}\n' >"${vault}/Infrastructure/Recurring Events/state.edn"
  cat >"${vault}/Infrastructure/Recurring Events/Events/weekly-audit.md" <<'EVENT'
---
id: weekly-audit
title: Weekly audit
description: 週次の棚卸し
schedule:
  type: cron
  value: "0 0 * * 1"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Ready
ticket-template:
  title: "Weekly audit {{scheduled-date}}"
enabled: true
---

## Ticket Template

## Summary

棚卸しする。
EVENT
}

start_holder() {
  local lock="$1" marker="$2" secs="$3" action="$4" vault="$5"
  bb "${holder}" "${lock}" "${marker}" "${secs}" "${action}" "${vault}" &
  holder_pid=$!
  for _ in $(seq 1 100); do
    [[ -f "${marker}" ]] && return 0
    sleep 0.1
  done
  fail "lock holder did not start"
}

stop_holder() {
  wait "${holder_pid}" || true
  holder_pid=""
}

# 例 1: 無関係な実行中チケット lock や常設 *.lock があっても起票される。
# (apply はそれらを読まない。HOME を差し替えて locks/ を置く。)
v1="${tmp}/v1"
make_vault "${v1}"
mkdir -p "${tmp}/home/.codex-task-board/locks"
touch "${tmp}/home/.codex-task-board/locks/gate-failure-budget.lock" \
  "${tmp}/home/.codex-task-board/locks/BOXP-1107.edn"
out="$(HOME="${tmp}/home" bb "${RUNNER}" --vault "${v1}" --today 2030-01-07 apply)"
grep -Fq $'created\tBOXP-4\tReady' <<<"${out}" || fail "unrelated locks blocked apply: ${out}"

# 例 2: runner が board lock を持ったまま BOXP-50 を作っている → 待って BOXP-51 で起票、BOXP-50 のカードは残る。
v2="${tmp}/v2"
make_vault "${v2}"
start_holder "${v2}/.task-board-locks/Task_Board.md.lock" "${tmp}/m2" 3 create-ticket "${v2}"
out="$(bb "${RUNNER}" --vault "${v2}" --today 2030-01-07 apply)"
stop_holder
grep -Fq $'created\tBOXP-51\tReady' <<<"${out}" || fail "apply did not wait for board lock / number after runner: ${out}"
grep -Fq 'Tickets/BOXP-50|' "${v2}/Boards/Task Board.md" || fail "runner card was lost"
grep -Fq 'Tickets/BOXP-51|' "${v2}/Boards/Task Board.md" || fail "recurring card missing"
grep -Fq '"BOXP-51"' "${v2}/Infrastructure/Recurring Events/state.edn" || fail "state does not record BOXP-51"

# 例 3: lock 待ちの間に同じ occurrence-key が state に記録された → 作らず already-created。
v3="${tmp}/v3"
make_vault "${v3}"
start_holder "${v3}/.task-board-locks/Task_Board.md.lock" "${tmp}/m3" 3 record-state "${v3}"
out="$(bb "${RUNNER}" --vault "${v3}" --today 2030-01-07 apply)"
stop_holder
grep -Fq $'already-created\tweekly-audit\tweekly-audit:2030-01-07' <<<"${out}" || fail "apply did not recheck state under lock: ${out}"
[[ ! -e "${v3}/Tickets/BOXP-4.md" ]] || fail "ticket created although state already had the occurrence"
grep -Fq 'weekly-audit:2030-01-07' "${v3}/Boards/Task Board.md" && fail "card created although state already had the occurrence"

# 例 4: 別の apply が実行中 → skipped、終了コード 0、何も書かない。
v4="${tmp}/v4"
make_vault "${v4}"
start_holder "${v4}/.task-board-locks/recurring-events-apply.lock" "${tmp}/m4" 5 none "${v4}"
rc=0
out="$(bb "${RUNNER}" --vault "${v4}" --today 2030-01-07 apply)" || rc=$?
kill "${holder_pid}" 2>/dev/null || true
stop_holder
[[ "${rc}" == 0 ]] || fail "skipped apply must exit 0 (rc=${rc})"
grep -Fq $'skipped\tapply-already-running' <<<"${out}" || fail "second apply was not skipped: ${out}"
[[ ! -e "${v4}/Tickets/BOXP-4.md" ]] || fail "skipped apply wrote a ticket"
grep -Fq 'weekly-audit' "${v4}/Infrastructure/Recurring Events/state.edn" && fail "skipped apply wrote state"

echo "recurring events lock tests passed"
