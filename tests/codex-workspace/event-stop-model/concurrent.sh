#!/usr/bin/env bash
set -euo pipefail
: "${TMPDIR:?Set TMPDIR to a private run workspace}"
repo="$(cd "$(dirname "$0")/../../.." && pwd)"
events="$repo/docker/codex-workspace/task-board/task_board_events.bb"
case_dir="$(mktemp -d "$TMPDIR/event-race.XXXXXX")"
trap 'rm -rf "$case_dir"' EXIT
export CODEX_TASK_BOARD_ROOT="$case_dir/state" CODEX_TASK_BOARD_VAULT="$case_dir/vault" EVENTS="$events"
mkdir -p "$CODEX_TASK_BOARD_VAULT/Tickets" "$CODEX_TASK_BOARD_VAULT/Boards"
printf '%s\n' '---' 'id: BOXP-1' 'run_epoch: epochA' '---' >"$CODEX_TASK_BOARD_VAULT/Tickets/BOXP-1.md"
printf '%s\n' '## Blocked' '- [ ] [[Tickets/BOXP-1|BOXP-1]]' >"$CODEX_TASK_BOARD_VAULT/Boards/Task Board.md"
cat >"$case_dir/diff.bb" <<'CLJ'
(load-file (System/getenv "EVENTS"))
((resolve 'task-board-events/detect-lane-changes!))
CLJ
for i in $(seq 1 25); do
  rm -rf "$CODEX_TASK_BOARD_ROOT"
  mkdir -p "$CODEX_TASK_BOARD_ROOT/outbox"
  printf '%s\n' '{"BOXP-1" "in-progress"}' >"$CODEX_TASK_BOARD_ROOT/outbox/board-lanes.edn"
  bb "$events" record BOXP-1 a in-progress blocked blocked >"$case_dir/runner.log" 2>&1 &
  runner=$!
  bb "$case_dir/diff.bb" >"$case_dir/diff.log" 2>&1 &
  diff=$!
  wait "$runner"
  wait "$diff"
  count="$(find "$CODEX_TASK_BOARD_ROOT/outbox/pending" -name '*.edn' | wc -l)"
  if [[ "$count" -ne 1 ]]; then
    printf 'iteration %s: %s events\n' "$i" "$count" >&2; exit 1
  fi
done
printf '25 concurrent runner/diff races passed\n'
