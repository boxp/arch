#!/usr/bin/env bash
# BOXP-855: control plane の Ansible Plan を安全条件付きで並列に流す supervisor。
# 仕様: Obsidian Projects/arch-ansible-plan/spec.md §5。要点:
#   - 最初に CP 上の run lock を shanghai-1→3 の順に取り run の終わりまで保持する (別 PR の run と CP Plan が重ならない)。
#     どれか1つでも失ったら未完了の CP をすべて止めて failure。待ち上限を超えたら全 CP skip cp-plan-lock。
#   - 競合確認 (GitHub API) が読めない時は、lock 取得・再開・lock 取得直後の確認で始めない (fail-closed)。
#   - 同時に Plan する CP の数は CP_PLAN_MAX_PARALLEL (1..3、不正値は 1)。
#   - 各 CP の Plan 前に CP 上の lock を取る (run・PR をまたいで同じ CP に1本)。
#   - 開始時に全 CP 健全・競合 run なしの時だけ並列。そうでなければ直列。
#   - 並列中に etcd/readyz 異常・probe 欠測・leader change・API 欠測を見たら degrade:
#     新規開始を止め、実行中は開始の早い1台だけ残して SIGSTOP、1台終わるたびに健全確認して1台ずつ再開。
#   - Apply/Upgrade の run が見えている間は yield: 新しい lock を取りに行かない (lock 待ちは取りやめ、lock を取った
#     直後に見えたら外す)。lock を持って実行中・停止中の Plan は止めずに続ける (Apply/Upgrade も同じ lock を取って
#     待つので重ならない。止めると互いに待つ)。
#   - 旧形式 Plan (lock を取らない) が見えている間は hold: 並列・直列を問わず実行中をすべて SIGSTOP し、
#     新しい開始・再開をしない。競合の確認は30秒ごとと、各 CP の開始・再開の直前に毎回。
#   - 止めた・強制終了した CP は、CP 上のモジュール実行が無いこと (quiet) を確かめるまで次を始めない (待ち上限なし)。
#   - 各 CP に status.json を必ず残す (success|failure|cancelled)。lock 待ち超えは skip cp-plan-lock。
#
# 差し替え可能なコマンド (テストは偽物を使う):
#   CP_PLAN_NODE_CMD NODE        lock 取得後の Plan 本体。0=成功、それ以外=失敗。
#   CP_PLAN_PROBE_CMD NODE       1行 "etcd=true|false readyz=<code> leader=<n|skip|missing>"。非0/空=欠測。
#                                skip は直近に取りに行った回の結果を引き継ぐ (未確認・読めないなら健全とみなさない)。
#   CP_PLAN_RUN_LOCK_CMD NODE WAIT  run lock (CP_PLAN_LOCK_CMD と同じ約束、静止待ちなし)。
#   CP_PLAN_LOCK_CMD NODE WAIT   lock を取れたら "ACQUIRED" を出し、kill まで保持。SSH 不達なら "UNREACHABLE"。
#   CP_PLAN_CONFLICT_CMD         競合があれば理由を1行ずつ出す。非0=API 欠測。
#   CP_PLAN_IDLE_CMD NODE        CP 上で ansible のモジュールが動いていなければ 0。それ以外は「動いている」。
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

read -r -a NODES <<<"${CP_PLAN_NODES:-shanghai-1 shanghai-2 shanghai-3}"
MAX_PARALLEL_RAW="${CP_PLAN_MAX_PARALLEL:-1}"
OUT="${CP_PLAN_OUTPUT_DIR:?CP_PLAN_OUTPUT_DIR is required}"
STATE="${CP_PLAN_STATE_DIR:?CP_PLAN_STATE_DIR is required}"
NODE_CMD="${CP_PLAN_NODE_CMD:-$SCRIPT_DIR/ansible-plan-cp-node.sh}"
PROBE_CMD="${CP_PLAN_PROBE_CMD:-$SCRIPT_DIR/ansible-plan-cp-probe.sh}"
LOCK_CMD="${CP_PLAN_LOCK_CMD:-$SCRIPT_DIR/ansible-plan-cp-lock.sh}"
RUN_LOCK_CMD="${CP_PLAN_RUN_LOCK_CMD:-$SCRIPT_DIR/ansible-plan-cp-run-lock.sh}"
CONFLICT_CMD="${CP_PLAN_CONFLICT_CMD:-$SCRIPT_DIR/ansible-plan-cp-conflicts.sh}"
IDLE_CMD="${CP_PLAN_IDLE_CMD:-$SCRIPT_DIR/ansible-plan-cp-idle.sh}"
PLAYBOOKS_DIR="${CP_PLAN_EXPECTED_PLAYBOOKS_DIR:-ansible/playbooks}"

to_ms() { awk -v s="$1" 'BEGIN{printf "%d", s * 1000}'; }
PROBE_INTERVAL_S="${CP_PLAN_PROBE_INTERVAL_SECONDS:-2}"
PROBE_TIMEOUT_S="${CP_PLAN_PROBE_TIMEOUT_SECONDS:-5}"
CONFLICT_INTERVAL_MS=$(to_ms "${CP_PLAN_CONFLICT_INTERVAL_SECONDS:-30}")
# 競合確認が読めなかった後、開始・再開の前に確かめ直す間隔
CONFLICT_RETRY_MS=$(to_ms "${CP_PLAN_CONFLICT_RETRY_SECONDS:-5}")
LOCK_WAIT_S="${CP_PLAN_LOCK_WAIT_SECONDS:-2400}"
NODE_TIMEOUT_MS=$(to_ms "${CP_PLAN_NODE_TIMEOUT_SECONDS:-2700}")
RESUME_WAIT_MS=$(to_ms "${CP_PLAN_RESUME_HEALTH_WAIT_SECONDS:-300}")
# 全体の締め切り (job 上限 120分から準備・後始末の分を引く)。過ぎたら未完了の CP は cancelled (spec §5.1)
DEADLINE_MS=$(to_ms "${CP_PLAN_DEADLINE_SECONDS:-6300}")
# 2回続けて異常なら degrade (BOXP-850 §5: 1s×3 では検出前に健全 member へ影響が出たため短くする)
BAD_THRESHOLD="${CP_PLAN_BAD_PROBE_THRESHOLD:-2}"
# 開始判断の probe 回数。初回 SSH 確立 (5〜30秒) で欠測になるため、欠測だけの回は確かめ直す (spec §5.1)
ADMISSION_ATTEMPTS="${CP_PLAN_ADMISSION_PROBE_ATTEMPTS:-8}"
[[ "$ADMISSION_ATTEMPTS" =~ ^[1-9][0-9]*$ ]] || ADMISSION_ATTEMPTS=8

mkdir -p "$OUT" "$STATE"
EVENTS="$STATE/events.tsv"
PROBES="$STATE/probes.tsv"
: >"$EVENTS"
: >"$PROBES"

now_ms() {
  local t
  t=$(date +%s%N)
  echo $((t / 1000000))
}
T0=$(now_ms)
event() { # event NAME [FIELDS...]  (列: 経過ms, name, fields...)
  local IFS=$'\t'
  echo "$(($(now_ms) - T0))"$'\t'"$*" >>"$EVENTS"
  echo "[cp-plan-supervisor] +$(($(now_ms) - T0))ms $*" >&2
}

event clock "$T0"

case "$MAX_PARALLEL_RAW" in
  1 | 2 | 3) MAX_PARALLEL="$MAX_PARALLEL_RAW" ;;
  *)
    MAX_PARALLEL=1
    event invalid-max-parallel "$MAX_PARALLEL_RAW"
    ;;
esac

# ---- per-node state -----------------------------------------------------------
# state: pending | locking | running | stopped | done
declare -A RUNLOCK_PID ST LOCK_PID WORK_PID START_MS RESULT STOP_SEQ BAD_ETCD BAD_READYZ BAD_PROBE BAD_LEADER LEADER LEADER_OK HEALTHY MISSED QUIET
for n in "${NODES[@]}"; do
  ST[$n]=pending
  BAD_ETCD[$n]=0
  BAD_READYZ[$n]=0
  BAD_PROBE[$n]=0
  BAD_LEADER[$n]=0
  LEADER[$n]=""
  LEADER_OK[$n]=unknown # 直近に取りに行った回の結果: unknown (未確認) | ok | bad
  HEALTHY[$n]=0
  QUIET[$n]=1
done
STOP_COUNTER=0

kill_group() { # kill_group SIGNAL PGID
  kill "-$1" -- "-$2" 2>/dev/null || true
}

# shellcheck disable=SC2329 # trap から呼ぶ
cleanup() {
  for n in "${NODES[@]}"; do
    if [ -n "${WORK_PID[$n]:-}" ] && [ "${ST[$n]}" != "done" ]; then
      kill_group CONT "${WORK_PID[$n]}"
      kill_group TERM "${WORK_PID[$n]}"
    fi
    [ -n "${LOCK_PID[$n]:-}" ] && kill_group TERM "${LOCK_PID[$n]}"
    [ -n "${RUNLOCK_PID[$n]:-}" ] && kill_group TERM "${RUNLOCK_PID[$n]}"
  done
}
trap cleanup EXIT
trap 'event signal TERM; exit 143' TERM INT

write_status() { # write_status NODE STATUS
  local node="$1" status="$2" expected='["control-plane"]'
  if [ -f "$PLAYBOOKS_DIR/node-${node}.yml" ]; then
    expected="[\"control-plane\",\"node-${node}\"]"
  fi
  printf '{"node":"%s","job_status":"%s","expected_playbooks":%s}\n' "$node" "$status" "$expected" \
    >"$OUT/${node}-status.json"
}

write_skip() { # write_skip NODE PLAYBOOK UNREACHABLE(0|1)
  local node="$1" playbook="$2" unreachable="$3"
  printf '{"node":"%s","playbook":"%s","has_changes":false,"stats":{"%s":{"ok":0,"changed":0,"skipped":1,"failures":0,"unreachable":%s}},"changed_tasks":[],"failed_tasks":[]}\n' \
    "$node" "$playbook" "$node" "$unreachable" >"$OUT/${node}-${playbook}.fmt.json"
}

release_lock() {
  local node="$1"
  if [ -n "${LOCK_PID[$node]:-}" ]; then
    kill_group TERM "${LOCK_PID[$node]}"
    LOCK_PID[$node]=""
  fi
}

finish() { # finish NODE STATUS
  local node="$1" status="$2"
  ST[$node]="done"
  RESULT[$node]="$status"
  release_lock "$node"
  write_status "$node" "$status"
  event finish "$node" "$status"
}

start_lock() {
  local node="$1"
  : >"$STATE/$node.lock.out"
  # 別セッション (= 別プロセスグループ) にして、Plan への SIGSTOP が heartbeat を止めないようにする
  setsid "$LOCK_CMD" "$node" "$LOCK_WAIT_S" >"$STATE/$node.lock.out" 2>"$STATE/$node.lock.err" </dev/null &
  LOCK_PID[$node]=$!
  ST[$node]=locking
  event lock-wait "$node"
}

start_work() {
  local node="$1"
  rm -f "$STATE/$node.rc"
  # shellcheck disable=SC2016 # 子の bash で展開する
  setsid bash -c '"$1" "$2"; echo $? >"$3"' _ "$NODE_CMD" "$node" "$STATE/$node.rc" \
    >"$STATE/$node.log" 2>&1 </dev/null &
  WORK_PID[$node]=$!
  START_MS[$node]=$(now_ms)
  ST[$node]=running
  event start "$node"
}

# ---- probes ------------------------------------------------------------------
probe_all() {
  local n pids=()
  for n in "${NODES[@]}"; do
    (
      line=$(timeout "$PROBE_TIMEOUT_S" "$PROBE_CMD" "$n" 2>/dev/null) || line=""
      echo "$line" >"$STATE/$n.probe"
    ) &
    pids+=($!)
  done
  wait "${pids[@]}" 2>/dev/null
  PROBE_ISSUE=""
  for n in "${NODES[@]}"; do
    local line etcd readyz leader
    line=$(head -n1 "$STATE/$n.probe" 2>/dev/null)
    echo "$(($(now_ms) - T0))"$'\t'"$n"$'\t'"${line:-MISSING}" >>"$PROBES"
    MISSED[$n]=0
    # 形が合わない行は欠測 (fail-closed)。leader は数値 (読めた) / skip (取らない回) / それ以外 (読めない)
    if ! [[ "$line" =~ ^etcd=([^ ]+)\ readyz=([0-9]{3})\ leader=([^ ]+)$ ]]; then line=""; fi
    if [ -z "$line" ]; then
      MISSED[$n]=1
      BAD_PROBE[$n]=$((BAD_PROBE[$n] + 1))
      HEALTHY[$n]=0
      [ "${BAD_PROBE[$n]}" -ge "$BAD_THRESHOLD" ] && PROBE_ISSUE="${PROBE_ISSUE:-probe-missing:$n}"
      continue
    fi
    BAD_PROBE[$n]=0
    etcd="${BASH_REMATCH[1]}"
    readyz="${BASH_REMATCH[2]}"
    leader="${BASH_REMATCH[3]}"
    if [ "$etcd" = true ]; then BAD_ETCD[$n]=0; else BAD_ETCD[$n]=$((BAD_ETCD[$n] + 1)); fi
    if [ "$readyz" = 200 ]; then BAD_READYZ[$n]=0; else BAD_READYZ[$n]=$((BAD_READYZ[$n] + 1)); fi
    if [[ "$leader" =~ ^[0-9]+$ ]]; then
      BAD_LEADER[$n]=0
      LEADER_OK[$n]=ok
    elif [ "$leader" != skip ]; then
      BAD_LEADER[$n]=$((BAD_LEADER[$n] + 1))
      LEADER_OK[$n]=bad
    fi
    # skip の回は直近に取りに行った回の結果を引き継ぐ。未確認・直近が読めない CP は健全とみなさない (spec §5.1)
    if [ "$etcd" = true ] && [ "$readyz" = 200 ] && [ "${LEADER_OK[$n]}" = ok ]; then HEALTHY[$n]=1; else HEALTHY[$n]=0; fi
    [ "${BAD_ETCD[$n]}" -ge "$BAD_THRESHOLD" ] && PROBE_ISSUE="${PROBE_ISSUE:-etcd-unhealthy:$n}"
    [ "${BAD_READYZ[$n]}" -ge "$BAD_THRESHOLD" ] && PROBE_ISSUE="${PROBE_ISSUE:-readyz-unhealthy:$n}"
    [ "${BAD_LEADER[$n]}" -ge "$BAD_THRESHOLD" ] && PROBE_ISSUE="${PROBE_ISSUE:-leader-missing:$n}"
    if [[ "$leader" =~ ^[0-9]+$ ]]; then
      if [[ "${LEADER[$n]}" =~ ^[0-9]+$ ]] && [ "$leader" -gt "${LEADER[$n]}" ]; then
        PROBE_ISSUE="${PROBE_ISSUE:-leader-change:$n}"
      fi
      LEADER[$n]="$leader"
    fi
  done
}

all_healthy() {
  local n
  for n in "${NODES[@]}"; do [ "${HEALTHY[$n]}" = 1 ] || return 1; done
  return 0
}

CONFLICT_FAILS=0
HOLD=0
YIELD=0
# sets CONFLICT_ISSUE (conflict:... | conflict-check-missing | ""), CONFLICT_REAL (最初の競合),
# CONFLICT_LEGACY (旧形式 Plan -> hold), CONFLICT_MUTATION (Apply/Upgrade、その他 -> yield)
check_conflicts() {
  local out line
  CONFLICT_ISSUE=""
  CONFLICT_REAL=""
  CONFLICT_LEGACY=""
  CONFLICT_MUTATION=""
  LAST_CONFLICT_MS=$(now_ms)
  if out=$("$CONFLICT_CMD" 2>"$STATE/conflict.err"); then
    CONFLICT_FAILS=0
    while IFS= read -r line; do
      [ -n "$line" ] || continue
      [ -z "$CONFLICT_REAL" ] && CONFLICT_REAL="conflict:$line"
      case "$line" in
        legacy-plan-running:*) [ -z "$CONFLICT_LEGACY" ] && CONFLICT_LEGACY="conflict:$line" ;;
        *) [ -z "$CONFLICT_MUTATION" ] && CONFLICT_MUTATION="conflict:$line" ;;
      esac
    done <<<"$out"
    CONFLICT_ISSUE="$CONFLICT_REAL"
  else
    CONFLICT_FAILS=$((CONFLICT_FAILS + 1))
    [ "$CONFLICT_FAILS" -ge 2 ] && CONFLICT_ISSUE="conflict-check-missing"
  fi
}

# 競合確認が読めないことを1回だけ記録する (読めたら戻す)
WAIT_NOTED=0
note_wait() {
  if [ "$WAIT_NOTED" = 0 ]; then
    WAIT_NOTED=1
    event wait conflict-check-missing
    echo "::warning::GitHub API for conflicting runs is unreadable; no control plane plan starts or resumes until it is readable" >&2
  fi
}
# その場で競合確認をして、読めたら 0。読めなければ 1 (fail-closed)。読めなかった直後は RETRY 間隔まで確かめ直さない。
conflicts_readable() {
  if [ "$CONFLICT_FAILS" -gt 0 ] && [ $(($(now_ms) - LAST_CONFLICT_MS)) -lt "$CONFLICT_RETRY_MS" ]; then
    # 直前 (見張りの確認を含む) に読めなかった。確かめ直さずに見送るが、見送ったことは記録する
    note_wait
    return 1
  fi
  check_conflicts
  if [ "$CONFLICT_FAILS" -gt 0 ]; then
    note_wait
    return 1
  fi
  WAIT_NOTED=0
  return 0
}

# ---- run lock (spec §5.1) ------------------------------------------------------
# shanghai-1 → 2 → 3 の順に1台ずつ取り、run の終わりまで保持する。待ちは全体で LOCK_WAIT_S まで。
# 不達の CP は飛ばして RUNLOCK_MISSING に入れる (その CP はこの run では Plan しない)。
# 0=過半数を保持、1=待ち上限超え、2=保持が過半数未満 (fail-closed: run どうしの排他を確かめられない)
RUNLOCK_MISSING=()
acquire_run_locks() {
  local n pid begin left held=0
  begin=$(now_ms)
  for n in "${NODES[@]}"; do
    left=$((LOCK_WAIT_S - ($(now_ms) - begin) / 1000))
    [ "$left" -ge 1 ] || left=1
    : >"$STATE/$n.runlock.out"
    setsid "$RUN_LOCK_CMD" "$n" "$left" >"$STATE/$n.runlock.out" 2>"$STATE/$n.runlock.err" </dev/null &
    pid=$!
    event runlock-wait "$n"
    while :; do
      if grep -q '^ACQUIRED' "$STATE/$n.runlock.out" 2>/dev/null; then
        RUNLOCK_PID[$n]=$pid
        held=$((held + 1))
        event runlock "$n"
        break
      elif grep -q '^UNREACHABLE' "$STATE/$n.runlock.out" 2>/dev/null; then
        event runlock-unreachable "$n"
        RUNLOCK_MISSING+=("$n")
        break
      elif ! kill -0 "$pid" 2>/dev/null; then
        event runlock-timeout "$n" "$(tr '\n' ' ' <"$STATE/$n.runlock.err" 2>/dev/null | cut -c1-200)"
        return 1
      fi
      sleep 0.1
    done
  done
  if [ $((held * 2)) -le "${#NODES[@]}" ]; then
    event runlock-minority "held=$held/${#NODES[@]}"
    return 2
  fi
  return 0
}

runlock_missing() { # runlock_missing NODE -> 0 なら run lock を持てなかった CP
  local m
  for m in "${RUNLOCK_MISSING[@]}"; do [ "$m" = "$1" ] && return 0; done
  return 1
}

acquire_run_locks
RUNLOCK_RC=$?
if [ "$RUNLOCK_RC" = 2 ]; then
  echo "::warning::control plane plan run lock is held on less than a majority of control planes; no control plane plan runs (fail-closed)" >&2
  for n in "${NODES[@]}"; do
    if runlock_missing "$n"; then write_skip "$n" ssh-connectivity 1; else write_skip "$n" cp-plan-lock 0; fi
    finish "$n" success
  done
  event end none failed=0
  exit 0
fi
if [ "$RUNLOCK_RC" != 0 ]; then
  echo "::warning::could not take the control plane plan run lock within ${LOCK_WAIT_S}s; control plane plans are skipped" >&2
  for n in "${NODES[@]}"; do
    write_skip "$n" cp-plan-lock 0
    finish "$n" success
  done
  event end none failed=0
  exit 0
fi

# run lock を持てなかった CP は、後で届いてもこの run では Plan しない (従来の SSH 不達と同じ skip 記録)
for n in "${RUNLOCK_MISSING[@]}"; do
  echo "::warning::control plane $n was unreachable when taking the plan run lock; it is not planned in this run" >&2
  write_skip "$n" ssh-connectivity 1
  finish "$n" success
done

# run lock の保持プロセスがどれか終わっていれば 0 (その CP を RUNLOCK_LOST に)
run_lock_lost() {
  local n
  RUNLOCK_LOST=""
  for n in "${NODES[@]}"; do
    if [ -n "${RUNLOCK_PID[$n]:-}" ] && ! kill -0 "${RUNLOCK_PID[$n]}" 2>/dev/null; then
      RUNLOCK_LOST="$n"
      return 0
    fi
  done
  return 1
}

# ---- admission ---------------------------------------------------------------
MODE=serial
REASON="max-parallel=1"
if [ "$MAX_PARALLEL" -gt 1 ]; then
  check_conflicts
  if [ "$CONFLICT_FAILS" -gt 0 ]; then
    REASON="conflict-check-missing"
  elif [ -n "$CONFLICT_LEGACY" ]; then
    REASON="$CONFLICT_LEGACY"
    HOLD=1
  elif [ -n "$CONFLICT_MUTATION" ]; then
    REASON="$CONFLICT_MUTATION"
    YIELD=1
  else
    for ((attempt = 1; attempt <= ADMISSION_ATTEMPTS; attempt++)); do
      probe_all
      if all_healthy; then
        MODE=parallel
        REASON="max-parallel=$MAX_PARALLEL"
        break
      fi
      # 応答して不健全な CP があればそこで直列。欠測だけなら次の回へ (最後の回は欠測の CP を理由に直列)
      responded_bad=""
      missing=""
      for n in "${NODES[@]}"; do
        [ "${HEALTHY[$n]}" = 1 ] && continue
        # 欠測と leader 未確認 (etcd/readyz は健全) は次の回で確かめ直す
        if [ "${MISSED[$n]}" = 1 ] || { [ "${LEADER_OK[$n]}" = unknown ] && [ "${BAD_ETCD[$n]}" = 0 ] && [ "${BAD_READYZ[$n]}" = 0 ]; }; then
          missing="${missing:+$missing,}$n"
        else
          responded_bad="${responded_bad:+$responded_bad,}$n"
        fi
      done
      if [ -n "$responded_bad" ]; then
        REASON="unhealthy-at-start:$responded_bad"
        break
      fi
      REASON="unhealthy-at-start:$missing"
      [ "$attempt" -lt "$ADMISSION_ATTEMPTS" ] && sleep "$PROBE_INTERVAL_S"
    done
    # 開始判断の欠測は見張りの連続回数に数えない
    for n in "${NODES[@]}"; do
      BAD_PROBE[$n]=0
      BAD_LEADER[$n]=0
    done
  fi
fi
LIMIT=1
[ "$MODE" = parallel ] && LIMIT="$MAX_PARALLEL"
event mode "$MODE" "$REASON"
[ "$HOLD" = 1 ] && event hold "$REASON"
[ "$YIELD" = 1 ] && event yield "$REASON"

degrade() { # degrade REASON [KEEP_ONE=1]  (KEEP_ONE=0 は hold: 1台も残さない)
  local reason="$1" keep_one="${2:-1}" n keep="" keep_ms=""
  MODE=degraded
  LIMIT=1
  if [ "$keep_one" = 1 ]; then event degrade "$reason"; fi
  for n in "${NODES[@]}"; do
    if [ "$keep_one" = 1 ] && [ "${ST[$n]}" = running ]; then
      if [ -z "$keep" ] || [ "${START_MS[$n]}" -lt "$keep_ms" ]; then
        keep="$n"
        keep_ms="${START_MS[$n]}"
      fi
    fi
  done
  for n in "${NODES[@]}"; do
    case "${ST[$n]}" in
      running)
        if [ "$n" != "$keep" ]; then
          kill_group STOP "${WORK_PID[$n]}"
          STOP_COUNTER=$((STOP_COUNTER + 1))
          STOP_SEQ[$n]=$STOP_COUNTER
          ST[$n]=stopped
          QUIET[$n]=0
          event stop "$n"
        fi
        ;;
      locking)
        # Plan 前の lock 待ちは取りやめて未開始に戻す (lock を握ったまま待たない)
        release_lock "$n"
        ST[$n]=pending
        event unlock "$n" degraded
        ;;
    esac
  done
}

enter_hold() {
  local reason="$1" n busy=0
  HOLD=1
  event hold "$reason"
  echo "::warning::conflicting run detected ($reason); control plane plans are paused until it finishes" >&2
  for n in "${NODES[@]}"; do
    case "${ST[$n]}" in running | stopped | locking) busy=1 ;; esac
  done
  # 何も走っていなければ mode はそのまま (直列の開始待ち)。走っていれば全台止めて以後1台ずつ。
  if [ "$busy" = 1 ] || [ "$MODE" = parallel ]; then degrade "$reason" 0; fi
}

# Apply/Upgrade の run を見たら譲る: lock 待ちは取りやめ、以後1台ずつ。lock を持つ実行中・停止中は止めない。
enter_yield() {
  local reason="$1" n
  YIELD=1
  event yield "$reason"
  echo "::warning::Apply/Upgrade run detected ($reason); no new control plane plan starts until it finishes (running plans keep their locks and finish)" >&2
  for n in "${NODES[@]}"; do
    if [ "${ST[$n]}" = locking ]; then
      release_lock "$n"
      ST[$n]=pending
      event unlock "$n" yield
    fi
  done
  if [ "$MODE" = parallel ]; then
    MODE=degraded
    LIMIT=1
  fi
}

# check_conflicts の結果で hold / yield に入る。hold・yield のどちらかに入ったら 1
apply_conflicts() {
  local entered=1
  if [ -n "$CONFLICT_LEGACY" ]; then
    [ "$HOLD" = 0 ] && enter_hold "$CONFLICT_LEGACY"
    entered=0
  fi
  if [ -n "$CONFLICT_MUTATION" ]; then
    [ "$YIELD" = 0 ] && enter_yield "$CONFLICT_MUTATION"
    entered=0
  fi
  return "$entered"
}

# 止めた・強制終了した CP がすべて CP 上で静止しているか (待ち上限なし)
all_quiet() {
  local n
  for n in "${NODES[@]}"; do [ "${QUIET[$n]}" = 1 ] || return 1; done
  return 0
}

# 新しい CP の lock を取りに行く直前の確認: hold・yield 中でなく、その場で確かめた競合 run も無いこと
start_allowed() {
  [ "$HOLD" = 0 ] && [ "$YIELD" = 0 ] || return 1
  conflicts_readable || return 1
  if apply_conflicts; then return 1; fi
  return 0
}

# 止めた CP を再開する直前の確認: hold (旧形式 Plan) だけが止める。yield 中は再開してよい (lock を持っているため)
resume_allowed() {
  [ "$HOLD" = 0 ] || return 1
  conflicts_readable || return 1
  apply_conflicts
  [ "$HOLD" = 0 ]
}

force_stop() { # force_stop NODE  (CONT→TERM→KILL。CP 上のモジュールは残りうるので quiet を確かめ直す)
  kill_group CONT "${WORK_PID[$1]}"
  kill_group TERM "${WORK_PID[$1]}"
  sleep 0.2
  kill_group KILL "${WORK_PID[$1]}"
  QUIET[$1]=0
}

# 並列中か: mode が parallel、または mode に関わらず Plan が2台以上実行中 (yield 後も lock を持つ Plan は並列のまま続くため)
multi_running() {
  local n c=0
  [ "$MODE" = parallel ] && return 0
  for n in "${NODES[@]}"; do [ "${ST[$n]}" = running ] && c=$((c + 1)); done
  [ "$c" -ge 2 ]
}

# ---- main loop ---------------------------------------------------------------
LAST_CONFLICT_MS=$(now_ms)
IDLE_SINCE_MS=""
while :; do
  remaining=0
  for n in "${NODES[@]}"; do [ "${ST[$n]}" != "done" ] && remaining=$((remaining + 1)); done
  [ "$remaining" -eq 0 ] && break

  now=$(now_ms)
  if [ $((now - T0)) -ge "$DEADLINE_MS" ]; then
    event deadline "$((now - T0))"
    echo "::warning::control plane plan reached the overall deadline; unfinished nodes are cancelled" >&2
    for n in "${NODES[@]}"; do
      case "${ST[$n]}" in
        running | stopped)
          kill_group CONT "${WORK_PID[$n]}"
          kill_group TERM "${WORK_PID[$n]}"
          sleep 0.2
          kill_group KILL "${WORK_PID[$n]}"
          finish "$n" cancelled
          ;;
        locking | pending) finish "$n" cancelled ;;
      esac
    done
    break
  fi
  # 0. run lock を失ったら別 run が CP Plan を始められる。未完了の CP をすべて止めて failure
  if run_lock_lost; then
    event run-lock-lost "$RUNLOCK_LOST"
    RUNLOCK_PID[$RUNLOCK_LOST]=""
    echo "::error::control plane plan run lock was lost on $RUNLOCK_LOST; unfinished control plane plans are stopped and marked failure" >&2
    for n in "${NODES[@]}"; do
      case "${ST[$n]}" in
        running | stopped)
          force_stop "$n"
          finish "$n" failure
          ;;
        locking | pending) finish "$n" failure ;;
      esac
    done
    break
  fi
  # 1. 終わった Plan・時間切れ
  for n in "${NODES[@]}"; do
    case "${ST[$n]}" in
      running | stopped)
        if [ -s "$STATE/$n.rc" ]; then
          rc=$(cat "$STATE/$n.rc")
          if [ "$rc" = 0 ]; then finish "$n" success; else finish "$n" failure; fi
        elif [ $((now - START_MS[$n])) -ge "$NODE_TIMEOUT_MS" ]; then
          force_stop "$n"
          finish "$n" cancelled
        elif ! kill -0 "${LOCK_PID[$n]:-0}" 2>/dev/null; then
          # lock を失った (SSH 断・heartbeat 切れ)。別 run が同じ CP の lock を取れるので止めて failure。
          event lock-lost "$n"
          LOCK_PID[$n]=""
          force_stop "$n"
          finish "$n" failure
        fi
        ;;
      locking)
        if grep -q '^ACQUIRED' "$STATE/$n.lock.out" 2>/dev/null; then
          event locked "$n"
          # lock 待ちの間に Apply/Upgrade・旧形式 Plan が始まっていないか、Plan を始める前に確かめ直す
          check_conflicts
          if [ "$CONFLICT_FAILS" -gt 0 ]; then
            # 読めなければ始めない (fail-closed)。lock を外して未開始に戻し、読めてから取り直す
            release_lock "$n"
            ST[$n]=pending
            event unlock "$n" check-missing
            note_wait
            continue
          fi
          WAIT_NOTED=0
          if [ -n "$CONFLICT_REAL" ]; then
            release_lock "$n"
            ST[$n]=pending
            if [ -n "$CONFLICT_MUTATION" ]; then event unlock "$n" yield; else event unlock "$n" hold; fi
            apply_conflicts
            continue
          fi
          start_work "$n"
        elif grep -q '^UNREACHABLE' "$STATE/$n.lock.out" 2>/dev/null; then
          # 従来の "Verify SSH connectivity" 失敗と同じ skip 記録にする
          event unreachable "$n"
          LOCK_PID[$n]=""
          write_skip "$n" ssh-connectivity 1
          finish "$n" success
        elif ! kill -0 "${LOCK_PID[$n]}" 2>/dev/null; then
          event lock-timeout "$n" "$(tr '\n' ' ' <"$STATE/$n.lock.err" 2>/dev/null | cut -c1-200)"
          LOCK_PID[$n]=""
          write_skip "$n" cp-plan-lock 0
          finish "$n" success
        fi
        ;;
    esac
  done

  # 2. 見張り
  probe_all
  # 止めた・強制終了した CP の静止確認: runner 側を止めても CP 上の実行中モジュールは終わるまで続く
  for n in "${NODES[@]}"; do
    if [ "${QUIET[$n]}" = 0 ]; then
      if timeout "$PROBE_TIMEOUT_S" "$IDLE_CMD" "$n" >/dev/null 2>&1 </dev/null; then
        QUIET[$n]=1
        event quiet "$n"
      fi
    fi
  done
  # 競合 run の確認はどの mode でも30秒ごと。競合があれば hold、消えたら unhold。
  if [ $((now - LAST_CONFLICT_MS)) -ge "$CONFLICT_INTERVAL_MS" ]; then
    check_conflicts
    apply_conflicts
    if [ "$CONFLICT_FAILS" = 0 ]; then
      if [ "$HOLD" = 1 ] && [ -z "$CONFLICT_LEGACY" ]; then
        HOLD=0
        event unhold
      fi
      if [ "$YIELD" = 1 ] && [ -z "$CONFLICT_MUTATION" ]; then
        YIELD=0
        event unyield
      fi
    elif multi_running && [ -n "$CONFLICT_ISSUE" ]; then
      degrade "$CONFLICT_ISSUE"
    fi
  fi
  if multi_running && [ -n "$PROBE_ISSUE" ]; then
    degrade "$PROBE_ISSUE"
  fi

  # 3. 開始・再開
  active=0
  for n in "${NODES[@]}"; do
    case "${ST[$n]}" in running | locking) active=$((active + 1)) ;; esac
  done
  if [ "$HOLD" = 1 ]; then
    : # 競合 run が消えるまで始めない・再開しない
  elif [ "$MODE" = parallel ] || [ "$MODE" = serial ]; then
    want=0
    for n in "${NODES[@]}"; do [ "${ST[$n]}" = pending ] && want=1; done
    if [ "$want" = 1 ] && [ "$active" -lt "$LIMIT" ]; then
      # 強制終了した CP の静止と、その場での競合確認が済むまで始めない
      if ! all_quiet || ! start_allowed; then active=$LIMIT; fi
    fi
    for n in "${NODES[@]}"; do
      [ "$active" -ge "$LIMIT" ] && break
      if [ "${ST[$n]}" = pending ]; then
        start_lock "$n"
        active=$((active + 1))
      fi
    done
  elif [ "$active" -eq 0 ]; then
    # degraded: 止めた順 → 未開始の順に1台。全 CP の健全を確認してから (待ち上限あり)。
    next="" next_seq=""
    for n in "${NODES[@]}"; do
      if [ "${ST[$n]}" = stopped ] && { [ -z "$next" ] || [ "${STOP_SEQ[$n]}" -lt "$next_seq" ]; }; then
        next="$n"
        next_seq="${STOP_SEQ[$n]}"
      fi
    done
    if [ -z "$next" ] && [ "$YIELD" = 0 ]; then
      for n in "${NODES[@]}"; do
        if [ "${ST[$n]}" = pending ]; then
          next="$n"
          break
        fi
      done
    fi
    if [ -n "$next" ]; then
      [ -z "$IDLE_SINCE_MS" ] && IDLE_SINCE_MS=$now
      why=""
      # 静止 (quiet) は待ち上限なしの必須条件。健全だけは待ち上限を超えたら従来の直列と同じく進む。
      if all_quiet; then
        if all_healthy; then
          why=healthy
        elif [ $((now - IDLE_SINCE_MS)) -ge "$RESUME_WAIT_MS" ]; then
          why=health-wait-exceeded
        fi
      fi
      if [ -n "$why" ]; then
        if [ "${ST[$next]}" = stopped ]; then
          resume_allowed || why=""
        else
          start_allowed || why=""
        fi
      fi
      if [ "$why" = health-wait-exceeded ]; then
        echo "::warning::control plane health did not recover within ${CP_PLAN_RESUME_HEALTH_WAIT_SECONDS:-300}s; continuing serially like the previous behaviour" >&2
      fi
      if [ -n "$why" ]; then
        IDLE_SINCE_MS=""
        if [ "${ST[$next]}" = stopped ]; then
          kill_group CONT "${WORK_PID[$next]}"
          ST[$next]=running
          QUIET[$next]=1
          event resume "$next" "$why"
        else
          event resume "$next" "$why"
          start_lock "$next"
        fi
      fi
    fi
  fi

  sleep "$PROBE_INTERVAL_S"
done

failed=0
for n in "${NODES[@]}"; do
  [ "${RESULT[$n]}" = success ] || failed=1
done
event end "$MODE" "failed=$failed"
exit "$failed"
