#!/usr/bin/env bash
# BOXP-1228: Codex Cron の中断された run の記録と 1 回だけの再実行の検査。
# 期待値は vault の Projects/codex-cron-recovery/spec.md（決まり・:retry の表・例）から書いている。
# 本物の scheduler / runner を隔離した cron root で動かし、process を SIGKILL して中断を作る。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CRON_DIR="${ROOT_DIR}/docker/codex-workspace/cron"
RUNNER="${CRON_DIR}/run-codex-cron.sh"

tmp="$(mktemp -d)"
pids=()
stop_all() {
  local pid
  for pid in "${pids[@]}"; do kill -KILL -- "-${pid}" 2>/dev/null || true; done
}
trap 'stop_all; rm -rf "${tmp}"' EXIT

fail() {
  echo "error: ${case_name:-setup}: $*" >&2
  exit 1
}

# 偽の claude: 呼ばれた回数・prompt・再実行の印を残し、hold がある間は終わらない
mkdir -p "${tmp}/bin"
cat >"${tmp}/bin/claude" <<'SH'
#!/usr/bin/env bash
n="$(mktemp "${FAKE_LOG}/call.XXXXXX")"
{ echo "retry_of=${CODEX_CRON_RETRY_OF:-}"; echo "trigger_env=${CODEX_CRON_TRIGGER:-}"; printf '%s\n' "${@: -1}"; } >"${n}"
if [[ -e "${FAKE_LOG}/daemon" ]]; then sleep 30 >/dev/null 2>&1 & fi
while [[ -e "${FAKE_LOG}/hold" ]]; do sleep 0.05; done
echo "agent done"
exit "$(cat "${FAKE_LOG}/exit" 2>/dev/null || echo 0)"
SH
chmod +x "${tmp}/bin/claude"

new_case() {
  case_name="$1"
  root="${tmp}/${case_name}"
  runs="${root}/runs/job"
  export FAKE_LOG="${root}/fake"
  mkdir -p "${root}/prompts" "${runs}" "${root}/locks" "${FAKE_LOG}"
  echo "Audit PRs." >"${root}/prompts/job.md"
}

# $1: job の追加 field、$2: schedule（既定はこの検査中に来ない時刻）、$3: enabled
write_jobs() {
  cat >"${root}/jobs.edn" <<EDN
{:version 1
 :jobs [{:id "job" :name "Job" :enabled ${3:-true} :runner "claude" :schedule "${2:-0 0 1 1 *}"
         :time-zone "Etc/UTC" :workdir "${root}" :output-root "${root}/runs" ${1:-}}]}
EDN
}

cron_env() {
  env -u CODEX_TASK_BOARD_VAULT -u CODEX_CRON_JOBS_FILE PATH="${tmp}/bin:${PATH}" CODEX_CRON_ROOT="${root}" \
    CODEX_CRON_SELECTOR="${CRON_DIR}/select-codex-cron-job.bb" CODEX_CRON_POLL_SECONDS=1 "$@"
}

# 別の process group で動かし、group ごと SIGKILL できるようにする（コンテナの消滅の代わり）
spawn() {
  set -m
  cron_env "$@" >>"${root}/out.log" 2>&1 &
  spawned=$!
  set +m
  pids+=("${spawned}")
}
kill_group() {
  kill -KILL -- "-$1" 2>/dev/null || true
  wait "$1" 2>/dev/null || true
}
wait_for() {
  local i
  for ((i = 0; i < 200; i++)); do
    if "$@"; then return 0; fi
    sleep 0.1
  done
  tail -n 20 "${root}/out.log" >&2 || true
  fail "timed out waiting for: $*"
}
calls() { find "${FAKE_LOG}" -name 'call.*' | wc -l; }
calls_are() { [[ "$(calls)" -eq "$1" ]]; }
run_count() { find "${runs}" -mindepth 1 -maxdepth 1 -type d | wc -l; }
has_summary() { [[ -e "${runs}/$1/summary.edn" ]]; }
newest_run() { find "${runs}" -mindepth 1 -maxdepth 1 -type d -printf '%f\n' | sort | tail -n 1; }
newest_done() { has_summary "$(newest_run)"; }
field() { bb -e '(prn (get (clojure.edn/read-string (slurp (first *command-line-args*))) (keyword (second *command-line-args*))))' "${runs}/$1/summary.edn" "$2"; }
expect_field() {
  local actual
  actual="$(field "$1" "$2")"
  [[ "${actual}" == "$3" ]] || fail "run $1 :$2 should be $3, got ${actual}"
}
expect_meta() { grep -Fxq -- "$2" "${runs}/$1/metadata.env" || fail "metadata of $1 should contain $2"; }

# summary のない run を置く。$1 run-id、$2 開始からの分、$3 trigger（空なら古い形式）
interrupted_run() {
  mkdir -p "${runs}/$1"
  {
    echo "job_id=job"
    echo "runner=claude"
    echo "model=m"
    echo "run_id=$1"
    echo "started_at=$(date -u -d "-$2 minutes" +%Y-%m-%dT%H:%M:%SZ)"
    if [[ -n "$3" ]]; then echo "trigger=$3"; fi
  } >"${runs}/$1/metadata.env"
}
recover() { cron_env bash "${RUNNER}" --recover job >>"${root}/out.log" 2>&1; }

case_scheduler_restart() { # 例 1・2: 予定の run が中断 → 起動時に 1 回だけ再実行、その中断はもう再実行しない
  new_case scheduler-restart
  write_jobs ":retry-interrupted-within-minutes 720" "* * * * *"
  touch "${FAKE_LOG}/hold"
  spawn bb "${CRON_DIR}/scheduler.bb"
  wait_for calls_are 1
  kill_group "${spawned}"
  local first second
  first="$(newest_run)"
  expect_meta "${first}" "trigger=schedule"
  has_summary "${first}" && fail "a killed run has no summary yet"

  write_jobs ":retry-interrupted-within-minutes 720"
  spawn bb "${CRON_DIR}/scheduler.bb"
  wait_for calls_are 2
  expect_field "${first}" status ":interrupted"
  expect_field "${first}" retry ":started"
  expect_field "${first}" exit-code "nil"
  expect_field "${first}" finished-at "nil"
  second="$(newest_run)"
  expect_meta "${second}" "trigger=retry"
  expect_meta "${second}" "retry_of=${first}"
  kill_group "${spawned}"

  rm "${FAKE_LOG}/hold"
  spawn bb "${CRON_DIR}/scheduler.bb"
  wait_for has_summary "${second}"
  sleep 2
  expect_field "${second}" status ":interrupted"
  expect_field "${second}" retry ":not-scheduled-run"
  calls_are 2 || fail "a rerun must not be rerun again (calls=$(calls))"
  kill_group "${spawned}"
}

case_retry_completes() { # 決まり 6: 再実行の印・prompt・summary。もう一度起動しても増えない
  new_case retry-completes
  write_jobs ":retry-interrupted-within-minutes 720"
  interrupted_run 20260101T000000Z 60 schedule
  recover || fail "recovery should succeed"
  local rerun call
  rerun="$(newest_run)"
  expect_field 20260101T000000Z retry ":started"
  expect_field "${rerun}" status ":ok"
  expect_field "${rerun}" retry-of '"20260101T000000Z"'
  call="$(find "${FAKE_LOG}" -name 'call.*')"
  grep -Fxq "retry_of=20260101T000000Z" "${call}" || fail "the agent should get CODEX_CRON_RETRY_OF"
  grep -Fxq "trigger_env=" "${call}" || fail "the trigger must not leak into the agent"
  grep -Fxq "Audit PRs." "${call}" || fail "the prompt should be kept"
  grep -Fq "再実行" "${call}" || fail "the prompt should say it is a rerun"
  recover || fail "a second recovery should succeed"
  calls_are 1 || fail "recovery must be idempotent (calls=$(calls))"
}

case_decision_table() { # :retry の表。どれも再実行しない
  local id=20260101T000000Z name jobfield age trigger want
  while IFS='|' read -r name jobfield age trigger want; do
    new_case "table-${name}"
    write_jobs "${jobfield}"
    interrupted_run "${id}" "${age}" "${trigger}"
    [[ "${name}" == superseded* ]] && interrupted_run 20260102T000000Z 1 manual
    [[ "${name}" == bad-start ]] && sed -i 's/^started_at=.*/started_at=unknown/' "${runs}/${id}/metadata.env"
    recover || fail "recovery should succeed"
    expect_field "${id}" status ":interrupted"
    expect_field "${id}" retry "${want}"
    calls_are 0 || fail "should not rerun"
  done <<'ROWS'
not-configured||1|schedule|:not-configured
zero|:retry-interrupted-within-minutes 0|1|schedule|:not-configured
manual|:retry-interrupted-within-minutes 720|1|manual|:not-scheduled-run
retry|:retry-interrupted-within-minutes 720|1|retry|:not-scheduled-run
legacy|:retry-interrupted-within-minutes 720|1||:not-scheduled-run
superseded|:retry-interrupted-within-minutes 720|10|schedule|:superseded
superseded-old|:retry-interrupted-within-minutes 720|900|schedule|:superseded
expired|:retry-interrupted-within-minutes 720|721|schedule|:expired
bad-start|:retry-interrupted-within-minutes 720|1|schedule|:expired
ROWS
}

case_window_edge() { # 決まり 4: 開始から N 分以内なら再実行する
  new_case window-edge
  write_jobs ":retry-interrupted-within-minutes 720"
  interrupted_run 20260101T000000Z 719 schedule
  recover || fail "recovery should succeed"
  expect_field 20260101T000000Z retry ":started"
  calls_are 1 || fail "should rerun once"
}

case_disabled() { # 決まり 4: 無効な job は再実行しない
  new_case disabled
  write_jobs ":retry-interrupted-within-minutes 720" "* * * * *" false
  interrupted_run 20260101T000000Z 1 schedule
  spawn bb "${CRON_DIR}/scheduler.bb"
  sleep 3
  calls_are 0 || fail "a disabled job must not run"
  recover && fail "recovery of a disabled job should fail"
  calls_are 0 || fail "a disabled job must not run"
  kill_group "${spawned}"
}

case_live_manual_run() { # 例 4: 手動 run が動いている間は何もしない
  new_case live-manual
  write_jobs ":retry-interrupted-within-minutes 720"
  touch "${FAKE_LOG}/hold"
  spawn bash "${RUNNER}" job
  wait_for calls_are 1
  local id code=0
  id="$(newest_run)"
  expect_meta "${id}" "trigger=manual"
  recover || code=$?
  [[ "${code}" -eq 75 ]] || fail "recovery should exit 75 while the job runs, got ${code}"
  has_summary "${id}" && fail "a live run must not be recorded as interrupted"
  code=0
  cron_env bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || code=$?
  [[ "${code}" -eq 75 ]] || fail "a second run should exit 75, got ${code}"
  [[ "$(run_count)" -eq 1 ]] || fail "a skipped start must not leave a run directory"
  rm "${FAKE_LOG}/hold"
  wait_for has_summary "${id}"
  expect_field "${id}" status ":ok"
}

case_next_run() { # 例 5: 中断の直後でも次の run は動き、前の run は記録される（lock は残らない）
  new_case next-run
  write_jobs ":retry-interrupted-within-minutes 720"
  touch "${FAKE_LOG}/hold"
  spawn env CODEX_CRON_TRIGGER=schedule bash "${RUNNER}" job
  wait_for calls_are 1
  local id
  id="$(newest_run)"
  kill_group "${spawned}"
  rm "${FAKE_LOG}/hold"
  mkdir "${root}/locks/job.lock" # 旧方式の残り
  cron_env bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || fail "the next run should start right away"
  expect_field "${id}" status ":interrupted"
  expect_field "${id}" retry ":next-run-started"
  calls_are 2 || fail "exactly one more run (calls=$(calls))"
  expect_field "$(newest_run)" status ":ok"
}

case_race() { # 例 7: 再実行と予定が同時に来ても 1 つだけ動く
  new_case race
  write_jobs ":retry-interrupted-within-minutes 720"
  interrupted_run 20260101T000000Z 5 schedule
  touch "${FAKE_LOG}/hold"
  local i
  for i in 1 2 3; do
    spawn bash "${RUNNER}" --recover job
    spawn env CODEX_CRON_TRIGGER=schedule CODEX_CRON_LOCK_WAIT_SECONDS=1 bash "${RUNNER}" job
  done
  wait_for calls_are 1
  sleep 3
  calls_are 1 || fail "only one process may run (calls=$(calls))"
  rm "${FAKE_LOG}/hold"
  wait_for newest_done
}

case_schedule_waits() { # 例 8: 短い間だけ lock が取られていても予定の回は失われない。手動は待たない
  new_case schedule-waits
  write_jobs ""
  spawn flock "${root}/locks/job.flock" sleep 4
  # shellcheck disable=SC2329 # called through wait_for
  held() { ! flock -n "${root}/locks/job.flock" true; }
  wait_for held
  local code=0
  cron_env bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || code=$?
  [[ "${code}" -eq 75 ]] || fail "a manual run should not wait, got ${code}"
  cron_env CODEX_CRON_TRIGGER=schedule bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || fail "the scheduled run was lost"
  calls_are 1 || fail "the scheduled run should run once (calls=$(calls))"
  expect_meta "$(newest_run)" "trigger=schedule"
}

case_existing_behaviour() { # 失敗は :error のまま、残った子 process は lock を持ち続けない、旧 lock は起動時に消える
  new_case existing
  write_jobs ":retry-interrupted-within-minutes 720"
  echo 3 >"${FAKE_LOG}/exit"
  touch "${FAKE_LOG}/daemon"
  local code=0
  cron_env bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || code=$?
  [[ "${code}" -eq 3 ]] || fail "exit code should be kept, got ${code}"
  local id
  id="$(newest_run)"
  expect_field "${id}" status ":error"
  sleep 1
  rm "${FAKE_LOG}/daemon" "${FAKE_LOG}/exit"
  cron_env bash "${RUNNER}" job >>"${root}/out.log" 2>&1 || fail "a leftover daemon must not hold the lock"
  mkdir "${root}/locks/job.lock" "${root}/locks/kept.lock"
  touch "${root}/locks/kept.lock/file"
  spawn bb "${CRON_DIR}/scheduler.bb"
  # shellcheck disable=SC2329 # called through wait_for
  gone() { [[ ! -e "${root}/locks/job.lock" ]]; }
  wait_for gone
  [[ -e "${root}/locks/kept.lock/file" ]] || fail "a non-empty directory must be kept"
  sleep 1
  expect_field "${id}" status ":error"
  calls_are 2 || fail "finished runs must not be rerun"
  kill_group "${spawned}"
}

all=(scheduler_restart retry_completes decision_table window_edge disabled live_manual_run next_run race schedule_waits existing_behaviour)
if [[ $# -gt 0 ]]; then all=("$@"); fi
# case は互いに独立（root も log も別）なので並べて動かす
jobs_=()
for c in "${all[@]}"; do
  (
    trap 'stop_all' EXIT
    "case_${c}"
    echo "ok ${c}"
  ) &
  jobs_+=("$!")
done
status=0
for j in "${jobs_[@]}"; do wait "${j}" || status=1; done
[[ "${status}" -eq 0 ]] || {
  echo "codex cron recovery tests FAILED" >&2
  exit 1
}
echo "codex cron recovery tests passed"
