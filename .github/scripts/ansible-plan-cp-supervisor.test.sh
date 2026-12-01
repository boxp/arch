#!/usr/bin/env bash
# BOXP-855: ansible-plan-cp-supervisor.sh の振る舞いテスト。
# 期待値は Obsidian の現行仕様 Projects/arch-ansible-plan/spec.md §5 の決まりと例から作っている
# (実装の出力を写したものではない)。ansible・probe・lock・GitHub API は偽物に差し替える。
# 偽の Plan は 0.1 秒ずつ進む loop なので、SIGSTOP 中は進まない。sampler が /proc の状態から
# 「実際に動いている (T でない) 偽 Plan の数」を 0.05 秒ごとに数える。
set -uo pipefail
# GitHub Actions の runner は子に SIGPIPE 無視を引き継ぐ。ローカルでも同じ条件で走らせる。
trap "" PIPE

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SUPERVISOR="$SCRIPT_DIR/ansible-plan-cp-supervisor.sh"
ROOT="$(mktemp -d)"
trap 'pkill -P $$ 2>/dev/null; rm -rf "$ROOT"' EXIT

PASS=0
FAIL=0
ok() {
  echo "ok   $*"
  PASS=$((PASS + 1))
}
ng() {
  echo "FAIL $*"
  FAIL=$((FAIL + 1))
}
check() { # check NAME EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then ok "$1"; else ng "$1 (expected '$2', got '$3')"; fi
}

# 偽 Plan が N 本以上始まるまで待つ (最大 20 秒)
wait_started() {
  local i
  for ((i = 0; i < 400; i++)); do
    set -- "$1" "$SCEN"/run/*.pid
    [ -e "$2" ] && [ $(($# - 1)) -ge "$1" ] && return 0
    sleep 0.05
  done
}

# ---- fakes -------------------------------------------------------------------
FAKES="$ROOT/fakes"
mkdir -p "$FAKES"

# 偽 Plan: $SCEN/<node>.ticks 回 0.1 秒進んで $SCEN/<node>.rc で終わる。pid と開始/終了を記録する。
cat >"$FAKES/node.sh" <<'EOF'
#!/usr/bin/env bash
node="$1"
ticks=$(cat "$SCEN/$node.ticks" 2>/dev/null || echo 10)
rc=$(cat "$SCEN/$node.rc" 2>/dev/null || echo 0)
echo "$$" >"$SCEN/run/$node.$$.pid"
mkdir -p "$CP_PLAN_OUTPUT_DIR"
for ((i = 0; i < ticks; i++)); do sleep 0.1; done
if [ -f "$SCEN/$node.skip" ]; then
  echo "{\"node\":\"$node\",\"playbook\":\"$(cat "$SCEN/$node.skip")\",\"has_changes\":false,\"stats\":{},\"changed_tasks\":[],\"failed_tasks\":[]}" \
    >"$CP_PLAN_OUTPUT_DIR/$node-$(cat "$SCEN/$node.skip").fmt.json"
else
  echo "{\"node\":\"$node\",\"playbook\":\"control-plane\",\"has_changes\":false,\"stats\":{},\"changed_tasks\":[],\"failed_tasks\":[]}" \
    >"$CP_PLAN_OUTPUT_DIR/$node-control-plane.fmt.json"
fi
rm -f "$SCEN/run/$node.$$.pid"
echo "$node" >>"$SCEN/finished"
exit "$rc"
EOF

# 偽 probe: $SCEN/<node>.probe があればその内容 (1 行) を、無ければ健全を返す。
# $SCEN/<node>.probe-fail があれば失敗 (欠測)。$SCEN/<node>.leader があれば leader の値。
cat >"$FAKES/probe.sh" <<'EOF'
#!/usr/bin/env bash
node="$1"
[ -f "$SCEN/$node.probe-fail" ] && exit 1
# $SCEN/<node>.probe-seq があれば呼ばれた回数目の行を使う (MISSING なら欠測)。行が尽きたら下へ。
if [ -f "$SCEN/$node.probe-seq" ]; then
  k=$(($(cat "$SCEN/$node.probe-count" 2>/dev/null || echo 0) + 1))
  echo "$k" >"$SCEN/$node.probe-count"
  line=$(sed -n "${k}p" "$SCEN/$node.probe-seq")
  [ "$line" = MISSING ] && exit 1
  [ -n "$line" ] && { echo "$line"; exit 0; }
fi
leader=$(cat "$SCEN/$node.leader" 2>/dev/null || echo 0)
if [ -f "$SCEN/$node.probe" ]; then cat "$SCEN/$node.probe"; else echo "etcd=true readyz=200 leader=$leader"; fi
EOF

# 偽 lock: 本物の flock を run をまたいで共有するローカルファイルで取る。
cat >"$FAKES/lock.sh" <<'EOF'
#!/usr/bin/env bash
node="$1"; wait="$2"
if [ -f "$SCEN/$node.unreachable" ]; then echo UNREACHABLE; exit 2; fi
# $SCEN/<node>.lock-drop-after があれば、取得からその秒数で保持側が終わる (SSH 断の代わり)
if [ -f "$SCEN/$node.lock-drop-after" ]; then
  (while sleep 1 && echo hb; do :; done) |
    flock -w "$wait" "$LOCKDIR/$node.lock" bash -c "echo ACQUIRED; sleep $(cat "$SCEN/$node.lock-drop-after")"
  exit 1
fi
# 本物と同じく、lock 保持側は heartbeat が途切れたら外す。supervisor はプロセスグループごと kill して外す。
(while sleep 1 && echo hb; do :; done) |
# $SCEN/<node>.conflict-on-acquire があれば、取れた瞬間にその内容を競合 run として出す (取得と再確認の間に Apply が始まる)
  flock -w "$wait" "$LOCKDIR/$node.lock" bash -c '[ -f "$SCEN/$0.conflict-on-acquire" ] && cp "$SCEN/$0.conflict-on-acquire" "$SCEN/conflict"; [ -f "$SCEN/$0.conflict-fail-on-acquire" ] && touch "$SCEN/conflict-fail"; echo ACQUIRED; while IFS= read -r -t 120 _; do :; done' "$node"
EOF

# 偽 run lock: CP 上の run lock (run どうしの相互排他) を run をまたいで共有するローカルファイルで取る。
# $SCEN/<node>.runlock-drop-after があれば取得からその秒数で保持側が終わる (SSH 断の代わり)。順番を $SCEN/runlock-order に残す。
cat >"$FAKES/runlock.sh" <<'EOF'
#!/usr/bin/env bash
node="$1"; wait="$2"
if [ -f "$SCEN/$node.unreachable" ]; then echo UNREACHABLE; exit 2; fi
# $SCEN/<node>.runlock-unreachable: run lock を取る時だけ不達 (後の CP lock・Plan では届く)
if [ -f "$SCEN/$node.runlock-unreachable" ]; then echo UNREACHABLE; exit 2; fi
drop=$(cat "$SCEN/$node.runlock-drop-after" 2>/dev/null || echo "")
(while sleep 1 && echo hb; do :; done) |
  flock -w "$wait" "$LOCKDIR/$node.run.lock" bash -c 'echo "$0" >>"$SCEN/runlock-order"; echo ACQUIRED; if [ -n "$1" ]; then sleep "$1"; exit 0; fi; while IFS= read -r -t 120 _; do :; done' "$node" "$drop"
EOF

# 偽 conflict: $SCEN/conflict の内容を出す。$SCEN/conflict-fail があれば API 失敗。
cat >"$FAKES/conflict.sh" <<'EOF'
#!/usr/bin/env bash
[ -f "$SCEN/conflict-fail" ] && exit 1
cat "$SCEN/conflict" 2>/dev/null || true
EOF
# 偽 idle: CP 上でモジュールが動いているか。$SCEN/<node>.busy があれば動いている (1)、無ければ静止 (0)。
cat >"$FAKES/idle.sh" <<'EOF2'
#!/usr/bin/env bash
[ -f "$SCEN/$1.busy" ] && exit 1
exit 0
EOF2
chmod +x "$FAKES"/*.sh

# ---- runner ------------------------------------------------------------------
new_scenario() {
  SCEN="$ROOT/$1"
  mkdir -p "$SCEN/run" "$SCEN/out" "$SCEN/state"
  export SCEN
  LOCKDIR="${LOCKDIR_OVERRIDE:-$SCEN/locks}"
  mkdir -p "$LOCKDIR"
  export LOCKDIR
}

# sampler: 偽 Plan のうち停止していないものの数を記録する (time_ms count nodes...)
sampler() {
  local log="$1"
  while :; do
    local n=0 nodes=""
    for f in "$SCEN"/run/*.pid; do
      [ -e "$f" ] || continue
      local pid st
      pid=$(cat "$f" 2>/dev/null) || continue
      st=$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null) || continue
      [ -n "$st" ] || continue
      if [ "$st" != "T" ]; then
        n=$((n + 1))
        nodes="$nodes $(basename "$f" | cut -d. -f1)"
      fi
    done
    echo "$(($(date +%s%N) / 1000000)) $n$nodes" >>"$log"
    sleep 0.05
  done
}

run_supervisor() { # run_supervisor MAX_PARALLEL [extra env...]
  local max="$1"
  shift
  sampler "$SCEN/samples" &
  local spid=$!
  env CP_PLAN_NODES="shanghai-1 shanghai-2 shanghai-3" \
    CP_PLAN_MAX_PARALLEL="$max" \
    CP_PLAN_OUTPUT_DIR="$SCEN/out" \
    CP_PLAN_STATE_DIR="$SCEN/state" \
    CP_PLAN_NODE_CMD="$FAKES/node.sh" \
    CP_PLAN_PROBE_CMD="$FAKES/probe.sh" \
    CP_PLAN_LOCK_CMD="$FAKES/lock.sh" \
    CP_PLAN_RUN_LOCK_CMD="$FAKES/runlock.sh" \
    CP_PLAN_CONFLICT_RETRY_SECONDS=0.3 \
    CP_PLAN_CONFLICT_CMD="$FAKES/conflict.sh" \
    CP_PLAN_IDLE_CMD="$FAKES/idle.sh" \
    CP_PLAN_PROBE_INTERVAL_SECONDS=0.2 \
    CP_PLAN_CONFLICT_INTERVAL_SECONDS=0.4 \
    CP_PLAN_LOCK_WAIT_SECONDS=30 \
    CP_PLAN_NODE_TIMEOUT_SECONDS=60 \
    CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=30 \
    CP_PLAN_EXPECTED_PLAYBOOKS_DIR="$SCEN/playbooks" \
    "$@" "$SUPERVISOR" >"$SCEN/stdout" 2>&1
  SUP_RC=$?
  kill "$spid" 2>/dev/null
  wait "$spid" 2>/dev/null
}

max_running() { awk 'BEGIN{m=0} $2>m{m=$2} END{print m}' "$SCEN/samples"; }
# degrade イベント以降 GRACE ms を過ぎてからの最大実行数
max_running_after_degrade() {
  local t t0
  t0=$(event_field clock)
  t=$(awk -F'\t' '$2=="degrade"{print $1; exit}' "$SCEN/state/events.tsv")
  [ -n "$t" ] || {
    echo "no-degrade"
    return
  }
  awk -v t="$((t0 + t))" 'BEGIN{m=0} $1>t+300 && $2>m{m=$2} END{print m}' "$SCEN/samples"
}
event_field() { awk -F'\t' -v e="$1" '$2==e{print $3; exit}' "$SCEN/state/events.tsv"; }
status_of() { jq -r .job_status "$SCEN/out/$1-status.json" 2>/dev/null || echo missing; }
# 開始判断 (mode イベント) までに記録された NODE の probe 回数
admission_rounds() {
  local m
  m=$(awk -F'\t' '$2=="mode"{print $1; exit}' "$SCEN/state/events.tsv")
  awk -F'\t' -v n="$1" -v m="$m" '$2==n && $1<=m' "$SCEN/state/probes.tsv" | wc -l | tr -d ' '
}
first_ms() { awk -F'\t' -v e="$1" '$2==e{print $1; exit}' "$SCEN/state/events.tsv"; }
ev_ms() { awk -F'\t' -v e="$1" -v n="$2" '$2==e && $3==n{print $1; exit}' "$SCEN/state/events.tsv"; }
rel_ms() { echo $(($1 / 1000000 - $(event_field clock))); } # epoch ns -> supervisor 経過 ms
# 経過 ms の区間 [FROM+300, TO) で動いていた偽 Plan の最大数 (FROM 直後は停止の反映待ち)
max_running_between() {
  local t0
  t0=$(event_field clock)
  awk -v a="$((t0 + $1 + 300))" -v b="$((t0 + $2))" 'BEGIN{m=0} $1>a && $1<b && $2>m{m=$2} END{print m}' "$SCEN/samples"
}
all_status() { echo "$(status_of shanghai-1),$(status_of shanghai-2),$(status_of shanghai-3)"; }

# ---- cases (spec §5.3 / §5.1) --------------------------------------------------

# 1. 上限3・健全・競合なし -> 3台同時、全体はほぼ1台分
new_scenario healthy-parallel
run_supervisor 3
check "healthy: mode is parallel" "parallel" "$(event_field mode)"
check "healthy: 3 plans run at once" "3" "$(max_running)"
check "healthy: all nodes success" "success,success,success" "$(all_status)"
check "healthy: supervisor exit 0" "0" "$SUP_RC"

# 2. 上限1 -> 直列 (従来どおり)
new_scenario max1
run_supervisor 1
check "max1: mode is serial" "serial" "$(event_field mode)"
check "max1: reason" "max-parallel=1" "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "max1: at most one plan at a time" "1" "$(max_running)"
check "max1: all success" "success,success,success" "$(all_status)"

# 3. 上限2 -> 同時2台まで
new_scenario max2
run_supervisor 2
check "max2: mode parallel" "parallel" "$(event_field mode)"
check "max2: at most two plans" "2" "$(max_running)"
check "max2: all success" "success,success,success" "$(all_status)"

# 4. 開始時に Apply の run がある -> 直列。Apply が消えるまで1台も lock を取りに行かない (yield)
new_scenario apply-at-start
echo "apply-ansible-running:123" >"$SCEN/conflict"
(
  sleep 1.5
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "apply-at-start: mode serial" "serial" "$(event_field mode)"
check "apply-at-start: reason recorded" "conflict:apply-ansible-running:123" "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "apply-at-start: yield (not hold)" "conflict:apply-ansible-running:123|" "$(event_field yield)|$(event_field hold)"
check "apply-at-start: unyield before first lock" "yes" \
  "$([ -n "$(first_ms unyield)" ] && [ "$(first_ms lock-wait)" -ge "$(first_ms unyield)" ] && echo yes || echo no)"
check "apply-at-start: no lock/plan before conflict cleared" "yes" \
  "$([ "$(first_ms lock-wait)" -ge "$(rel_ms "$(cat "$SCEN/conflict-cleared")")" ] && echo yes || echo no)"
check "apply-at-start: one at a time" "1" "$(max_running)"
check "apply-at-start: all success" "success,success,success" "$(all_status)"

# 4b. 開始時に旧形式 Plan が消えないまま締め切り -> 1台も始めず全 CP cancelled
new_scenario legacy-never-clears
echo "legacy-plan-running:77" >"$SCEN/conflict"
run_supervisor 1 CP_PLAN_DEADLINE_SECONDS=2
check "legacy-never-clears: no lock taken" "" "$(event_field lock-wait)"
check "legacy-never-clears: statuses" "cancelled,cancelled,cancelled" "$(all_status)"
check "legacy-never-clears: supervisor exit 1" "1" "$SUP_RC"

# 4c. 上限1で Plan 中に Apply が現れる -> 実行中の shanghai-1 は止めずに完走 (yield)。
#     Apply が消えるまで shanghai-2 の lock を取りに行かない (spec §5.3)
new_scenario serial-apply-midrun
echo 15 >"$SCEN/shanghai-1.ticks"
(
  sleep 0.6
  echo "apply-ansible-running:5" >"$SCEN/conflict"
  sleep 2.5
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 1
wait
check "serial-apply: yield reason" "conflict:apply-ansible-running:5" "$(event_field yield)"
check "serial-apply: no hold, no stop" "|" "$(event_field hold)|$(event_field stop)"
check "serial-apply: shanghai-1 kept running during yield" "1" "$(max_running_between "$(first_ms yield)" "$(ev_ms finish shanghai-1)")"
check "serial-apply: shanghai-2 not locked before apply cleared" "yes" \
  "$([ "$(ev_ms lock-wait shanghai-2)" -ge "$(rel_ms "$(cat "$SCEN/conflict-cleared")")" ] && echo yes || echo no)"
check "serial-apply: one at a time" "1" "$(max_running)"
check "serial-apply: all success" "success,success,success" "$(all_status)"

# 4d. Upgrade Kubernetes の run も Apply と同じく yield
new_scenario serial-upgrade-midrun
echo 15 >"$SCEN/shanghai-1.ticks"
(
  sleep 0.6
  echo "upgrade-k8s-running:6" >"$SCEN/conflict"
  sleep 1.5
  rm -f "$SCEN/conflict"
) &
run_supervisor 1
wait
check "serial-upgrade: yield reason" "conflict:upgrade-k8s-running:6" "$(event_field yield)"
check "serial-upgrade: no hold" "" "$(event_field hold)"
check "serial-upgrade: all success" "success,success,success" "$(all_status)"

# 4e. 上限1で Plan 中に旧形式 Plan が現れる -> 実行中も止めて (hold)、消えてから再開
new_scenario serial-conflict-midrun
echo 20 >"$SCEN/shanghai-1.ticks"
(
  sleep 0.8
  echo "legacy-plan-running:5" >"$SCEN/conflict"
  sleep 2.0
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 1
wait
check "serial-conflict: hold reason" "conflict:legacy-plan-running:5" "$(event_field hold)"
check "serial-conflict: nothing runs during hold" "0" "$(max_running_between "$(first_ms hold)" "$(rel_ms "$(cat "$SCEN/conflict-cleared")")")"
check "serial-conflict: resumed after unhold" "yes" \
  "$([ "$(first_ms resume)" -ge "$(first_ms unhold)" ] && echo yes || echo no)"
check "serial-conflict: one at a time" "1" "$(max_running)"
check "serial-conflict: all success" "success,success,success" "$(all_status)"

# 5. 開始時に shanghai-2 の etcd が不健全 -> 直列で開始
new_scenario unhealthy-at-start
echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-2.probe"
run_supervisor 3
check "unhealthy-at-start: mode serial" "serial" "$(event_field mode)"
check "unhealthy-at-start: one at a time" "1" "$(max_running)"
check "unhealthy-at-start: all success" "success,success,success" "$(all_status)"

# 6. 並列中に shanghai-3 の etcd /health が false -> degrade、以後動くのは1台以下、全 CP 完了
new_scenario degrade-etcd
echo 30 >"$SCEN/shanghai-1.ticks"
echo 30 >"$SCEN/shanghai-2.ticks"
echo 30 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-3.probe"
  sleep 1.5
  rm -f "$SCEN/shanghai-3.probe"
) &
run_supervisor 3
check "degrade-etcd: started parallel" "parallel" "$(event_field mode)"
check "degrade-etcd: degrade reason" "etcd-unhealthy:shanghai-3" "$(event_field degrade)"
check "degrade-etcd: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "degrade-etcd: all success" "success,success,success" "$(all_status)"
check "degrade-etcd: earliest kept, others stopped then resumed in order" \
  "shanghai-2,shanghai-3" "$(awk -F'\t' '$2=="resume"{print $3}' "$SCEN/state/events.tsv" | paste -sd,)"
check "degrade-etcd: resume waited for health" "yes" \
  "$(awk -F'\t' '$2=="resume" && $4=="healthy"{f=1} END{print f?"yes":"no"}' "$SCEN/state/events.tsv")"

# 7. probe 欠測 (2回続けて取れない) -> degrade
new_scenario degrade-missing
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  touch "$SCEN/shanghai-2.probe-fail"
  sleep 1.5
  rm -f "$SCEN/shanghai-2.probe-fail"
) &
run_supervisor 3
check "degrade-missing: reason" "probe-missing:shanghai-2" "$(event_field degrade)"
check "degrade-missing: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "degrade-missing: all success" "success,success,success" "$(all_status)"

# 8. leader change -> degrade
new_scenario degrade-leader
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  echo 1 >"$SCEN/shanghai-1.leader"
) &
run_supervisor 3
check "degrade-leader: reason" "leader-change:shanghai-1" "$(event_field degrade)"
check "degrade-leader: <=1 running after degrade" "1" "$(max_running_after_degrade)"

# 9. 並列中に Apply の run が現れる -> yield: 実行中の3台は止めずに完走 (Apply は lock で待つ)
new_scenario parallel-apply
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  # 3台とも始まってから Apply を出す (起動の遅れで yield が3台目の開始より先になると例の前提が崩れる)
  wait_started 3
  echo "apply-ansible-running:9" >"$SCEN/conflict"
  sleep 3.0
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "parallel-apply: yield reason" "conflict:apply-ansible-running:9" "$(event_field yield)"
check "parallel-apply: no hold, no stop" "|" "$(event_field hold)|$(event_field stop)"
check "parallel-apply: 3 keep running during yield" "3" "$(max_running_between "$(first_ms yield)" "$(($(first_ms yield) + 800))")"
check "parallel-apply: all success" "success,success,success" "$(all_status)"

# 9a. 並列中に Apply の run で yield した後に異常が起きても degrade する (spec §5.1: mode に関わらず2台以上実行中なら見張る)
new_scenario yield-then-unhealthy
echo 30 >"$SCEN/shanghai-1.ticks"
echo 30 >"$SCEN/shanghai-2.ticks"
echo 30 >"$SCEN/shanghai-3.ticks"
(
  wait_started 3
  echo "apply-ansible-running:11" >"$SCEN/conflict"
  sleep 0.8
  echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-2.probe"
  sleep 0.8
  rm -f "$SCEN/shanghai-2.probe"
  sleep 4.0
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "yield-then-unhealthy: yield seen" "conflict:apply-ansible-running:11" "$(event_field yield)"
check "yield-then-unhealthy: degraded after yield" "etcd-unhealthy:shanghai-2" "$(event_field degrade)"
check "yield-then-unhealthy: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "yield-then-unhealthy: all success" "success,success,success" "$(all_status)"

# 9b. degrade で止めた CP は yield 中でも再開する (lock を持っているため。止めたままだと Apply と互いに待つ)
new_scenario yield-resume
echo 15 >"$SCEN/shanghai-1.ticks"
echo 15 >"$SCEN/shanghai-2.ticks"
echo 15 >"$SCEN/shanghai-3.ticks"
(
  sleep 0.6
  echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-3.probe"
  sleep 0.8
  rm -f "$SCEN/shanghai-3.probe"
  echo "apply-ansible-running:10" >"$SCEN/conflict"
  sleep 6.0
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "yield-resume: degraded first" "etcd-unhealthy:shanghai-3" "$(event_field degrade)"
check "yield-resume: yield seen" "conflict:apply-ansible-running:10" "$(event_field yield)"
check "yield-resume: stopped nodes resumed during yield" "yes" \
  "$(
    c=$(rel_ms "$(cat "$SCEN/conflict-cleared")")
    [ -n "$(ev_ms resume shanghai-2)" ] && [ -n "$(ev_ms resume shanghai-3)" ] && [ "$(ev_ms resume shanghai-3)" -lt "$c" ] && echo yes || echo no
  )"
check "yield-resume: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "yield-resume: all success" "success,success,success" "$(all_status)"

# 9c. 並列中に旧形式 Plan が現れる -> hold: 全台止め、消えてから1台ずつ
new_scenario degrade-conflict
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  echo "legacy-plan-running:9" >"$SCEN/conflict"
  sleep 2.0
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "degrade-conflict: hold reason" "conflict:legacy-plan-running:9" "$(event_field hold)"
check "degrade-conflict: nothing runs during hold" "0" "$(max_running_between "$(first_ms hold)" "$(rel_ms "$(cat "$SCEN/conflict-cleared")")")"
check "degrade-conflict: <=1 running after unhold" "1" "$(max_running_between "$(first_ms unhold)" 999999999)"
check "degrade-conflict: all success" "success,success,success" "$(all_status)"

# 10. GitHub API が2回続けて読めない -> degrade (欠測)
new_scenario degrade-api
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  touch "$SCEN/conflict-fail"
  sleep 3.0
  date +%s%N >"$SCEN/api-back"
  rm -f "$SCEN/conflict-fail"
) &
run_supervisor 3
wait
check "degrade-api: reason" "conflict-check-missing" "$(event_field degrade)"
check "degrade-api: <=1 running after degrade" "1" "$(max_running_after_degrade)"
# 読めない間は止めた CP を再開しない (fail-closed、spec §5.1)
check "degrade-api: no resume while API unreadable" "yes" \
  "$([ "$(first_ms resume)" -ge "$(rel_ms "$(cat "$SCEN/api-back")")" ] && echo yes || echo no)"
check "degrade-api: all success" "success,success,success" "$(all_status)"

# 11. 開始時に GitHub API が読めない -> 直列。読めるまで1台も lock を取りに行かない (fail-closed、spec §5.1/§5.3)
new_scenario api-at-start
touch "$SCEN/conflict-fail"
(
  # 開始判断 (mode) の後に戻す。runner の速さに依らず「開始判断の時点では読めない」を作る
  until grep -q "	mode	" "$SCEN/state/events.tsv" 2>/dev/null; do sleep 0.05; done
  sleep 1.0
  date +%s%N >"$SCEN/api-back"
  rm -f "$SCEN/conflict-fail"
) &
run_supervisor 3
wait
check "api-at-start: serial" "serial" "$(event_field mode)"
check "api-at-start: wait recorded" "conflict-check-missing" "$(event_field wait)"
check "api-at-start: no lock before API readable" "yes" \
  "$([ "$(first_ms lock-wait)" -ge "$(rel_ms "$(cat "$SCEN/api-back")")" ] && echo yes || echo no)"
check "api-at-start: one at a time" "1" "$(max_running)"
check "api-at-start: all success" "success,success,success" "$(all_status)"

# 11b. 上限1で shanghai-1 の Plan 中に API が読めなくなる -> shanghai-1 は完走、読めるまで shanghai-2 を始めない
new_scenario api-midrun-serial
echo 10 >"$SCEN/shanghai-1.ticks"
(
  sleep 0.5
  touch "$SCEN/conflict-fail"
  sleep 2.5
  date +%s%N >"$SCEN/api-back"
  rm -f "$SCEN/conflict-fail"
) &
run_supervisor 1
wait
check "api-midrun: shanghai-1 not stopped" "" "$(event_field stop)"
check "api-midrun: shanghai-2 not locked before API readable" "yes" \
  "$([ "$(ev_ms lock-wait shanghai-2)" -ge "$(rel_ms "$(cat "$SCEN/api-back")")" ] && echo yes || echo no)"
check "api-midrun: all success" "success,success,success" "$(all_status)"

# 11c. API が読めないまま締め切り -> 1台も始めず全 CP cancelled
new_scenario api-never-back
touch "$SCEN/conflict-fail"
run_supervisor 1 CP_PLAN_DEADLINE_SECONDS=2
check "api-never-back: no lock taken" "" "$(event_field lock-wait)"
check "api-never-back: statuses" "cancelled,cancelled,cancelled" "$(all_status)"

# 11d. lock を取った直後の確認で API が読めない -> Plan を始めずに lock を外し、読めてから取り直す
new_scenario api-fail-on-acquire
touch "$SCEN/shanghai-1.conflict-fail-on-acquire"
(
  while [ ! -f "$SCEN/conflict-fail" ]; do sleep 0.05; done
  rm -f "$SCEN/shanghai-1.conflict-fail-on-acquire"
  sleep 1.5
  date +%s%N >"$SCEN/api-back"
  rm -f "$SCEN/conflict-fail"
) &
run_supervisor 1
wait
check "api-fail-on-acquire: unlocked" "check-missing" \
  "$(awk -F"\t" '$2=="unlock" && $3=="shanghai-1"{print $4; exit}' "$SCEN/state/events.tsv")"
check "api-fail-on-acquire: start after API readable" "yes" \
  "$([ "$(ev_ms start shanghai-1)" -ge "$(rel_ms "$(cat "$SCEN/api-back")")" ] && echo yes || echo no)"
check "api-fail-on-acquire: all success" "success,success,success" "$(all_status)"

# 12. shanghai-2 の Plan が失敗 -> その CP だけ failure、他は success、supervisor は非0
new_scenario node-failure
echo 2 >"$SCEN/shanghai-2.rc"
run_supervisor 3
check "node-failure: statuses" "success,failure,success" "$(all_status)"
check "node-failure: supervisor exit 1" "1" "$SUP_RC"

# 13. CP ごとの時間上限 -> cancelled
new_scenario node-timeout
echo 200 >"$SCEN/shanghai-1.ticks"
run_supervisor 3 CP_PLAN_NODE_TIMEOUT_SECONDS=2
check "node-timeout: statuses" "cancelled,success,success" "$(all_status)"
check "node-timeout: supervisor exit 1" "1" "$SUP_RC"
left=0
for f in "$SCEN"/run/*.pid; do [ -e "$f" ] && kill -0 "$(cat "$f")" 2>/dev/null && left=$((left + 1)); done
check "node-timeout: no fake plan left" "0" "$left"

# 14. lock 待ち上限 -> skip cp-plan-lock (他の run が shanghai-3 の lock を握っている)
new_scenario lock-timeout
(flock "$LOCKDIR/shanghai-3.lock" sleep 6) &
sleep 0.2
run_supervisor 3 CP_PLAN_LOCK_WAIT_SECONDS=1
check "lock-timeout: shanghai-3 skip record" "cp-plan-lock" \
  "$(jq -r .playbook "$SCEN/out/shanghai-3-cp-plan-lock.fmt.json" 2>/dev/null)"
check "lock-timeout: statuses (skip is success like other skips)" "success,success,success" "$(all_status)"
check "lock-timeout: shanghai-3 plan never ran" "no" "$(grep -qx shanghai-3 "$SCEN/finished" && echo yes || echo no)"
wait

# 14b. SSH 不達 -> 従来と同じ skip ssh-connectivity (Plan は走らない)
new_scenario unreachable
touch "$SCEN/shanghai-1.unreachable"
run_supervisor 3
check "unreachable: skip record" "ssh-connectivity" \
  "$(jq -r .playbook "$SCEN/out/shanghai-1-ssh-connectivity.fmt.json" 2>/dev/null)"
check "unreachable: unreachable count" "1" \
  "$(jq -r '.stats["shanghai-1"].unreachable' "$SCEN/out/shanghai-1-ssh-connectivity.fmt.json" 2>/dev/null)"
check "unreachable: statuses" "success,success,success" "$(all_status)"

# 15. 2つの run が同時 (別 PR) -> run lock で CP Plan を動かす run は同時に1本 (spec §5.1 run lock)
LOCKDIR_OVERRIDE="$ROOT/shared-locks"
new_scenario cross-a
SCEN_A="$SCEN"
new_scenario cross-b
SCEN_B="$SCEN"
unset LOCKDIR_OVERRIDE
mkdir -p "$ROOT/cross-run"
for s in "$SCEN_A" "$SCEN_B"; do for n in 1 2 3; do echo 8 >"$s/shanghai-$n.ticks"; done; done
cross_sampler() {
  while :; do
    local line=""
    for s in "$SCEN_A" "$SCEN_B"; do
      for f in "$s"/run/*.pid; do
        [ -e "$f" ] || continue
        local pid st
        pid=$(cat "$f" 2>/dev/null) || continue
        st=$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null) || continue
        [ -n "$st" ] && [ "$st" != T ] && line="$line $(basename "$s"):$(basename "$f" | cut -d. -f1)"
      done
    done
    echo "$line" >>"$ROOT/cross-run/samples"
    sleep 0.05
  done
}
cross_sampler &
CSP=$!
(
  SCEN="$SCEN_A"
  LOCKDIR="$ROOT/shared-locks"
  export SCEN LOCKDIR
  run_supervisor 3
) &
PA=$!
(
  SCEN="$SCEN_B"
  LOCKDIR="$ROOT/shared-locks"
  export SCEN LOCKDIR
  run_supervisor 3
) &
PB=$!
wait "$PA" "$PB"
kill "$CSP" 2>/dev/null
wait "$CSP" 2>/dev/null
check "cross-run: plans of the two runs never at once" "no" \
  "$(grep -q "cross-a:.*cross-b:\|cross-b:.*cross-a:" "$ROOT/cross-run/samples" && echo yes || echo no)"
check "cross-run: both runs ran in parallel mode" "parallel,parallel" \
  "$(awk -F"\t" '$2=="mode"{print $3; exit}' "$SCEN_A/state/events.tsv"),$(awk -F"\t" '$2=="mode"{print $3; exit}' "$SCEN_B/state/events.tsv")"
check "cross-run: total concurrent plans <= 3" "yes" \
  "$(awk 'NF>m{m=NF} END{print (m<=3)?"yes":"no"}' "$ROOT/cross-run/samples")"
SCEN="$SCEN_A"
check "cross-run: run A all success" "success,success,success" "$(all_status)"
SCEN="$SCEN_B"
check "cross-run: run B all success" "success,success,success" "$(all_status)"

# 16. degrade 後に不健全のまま -> 健全待ち上限で次へ進む (警告を残す)、全 CP 完了
new_scenario resume-unhealthy
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  echo "etcd=true readyz=500 leader=0" >"$SCEN/shanghai-2.probe"
) &
run_supervisor 3 CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=1
check "resume-unhealthy: degrade reason" "readyz-unhealthy:shanghai-2" "$(event_field degrade)"
check "resume-unhealthy: resumed after health wait" "health-wait-exceeded" \
  "$(awk -F'\t' '$2=="resume"{print $4; exit}' "$SCEN/state/events.tsv")"
check "resume-unhealthy: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "resume-unhealthy: all success" "success,success,success" "$(all_status)"

# 17. status.json の expected_playbooks に node 固有 playbook を含める
new_scenario expected-playbooks
mkdir -p "$SCEN/playbooks"
touch "$SCEN/playbooks/node-shanghai-2.yml"
run_supervisor 3
check "expected-playbooks: shanghai-2 includes node playbook" '["control-plane","node-shanghai-2"]' \
  "$(jq -c .expected_playbooks "$SCEN/out/shanghai-2-status.json")"
check "expected-playbooks: shanghai-1 only control-plane" '["control-plane"]' \
  "$(jq -c .expected_playbooks "$SCEN/out/shanghai-1-status.json")"

# 19. 開始時の初回欠測 (SSH 確立待ち) は次の回で確かめ直す -> 3回目に全台健全なら並列 (spec §5.3)
new_scenario admission-missing-then-healthy
H='etcd=true readyz=200 leader=0'
printf 'MISSING\n%s\n' "$H" >"$SCEN/shanghai-1.probe-seq"
printf 'MISSING\n%s\n' "$H" >"$SCEN/shanghai-2.probe-seq"
printf 'MISSING\nMISSING\n%s\n' "$H" >"$SCEN/shanghai-3.probe-seq"
run_supervisor 2
check "admission-missing: mode parallel" "parallel" "$(event_field mode)"
check "admission-missing: two at once" "2" "$(max_running)"
check "admission-missing: missing recorded" "4" "$(awk -F'\t' 'NR<=9 && $3=="MISSING"' "$SCEN/state/probes.tsv" | wc -l | tr -d ' ')"
check "admission-missing: all success" "success,success,success" "$(all_status)"

# 20. 開始時に応答して不健全ならそれ以上試さず直列
new_scenario admission-missing-then-unhealthy
printf 'MISSING\n' >"$SCEN/shanghai-1.probe-seq"
printf '%s\netcd=true readyz=503 leader=0\n' "$H" >"$SCEN/shanghai-2.probe-seq"
run_supervisor 2
check "admission-unhealthy: mode serial" "serial" "$(event_field mode)"
check "admission-unhealthy: reason" "unhealthy-at-start:shanghai-2" "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "admission-unhealthy: two rounds only" "2" "$(admission_rounds shanghai-2)"
check "admission-unhealthy: one at a time" "1" "$(max_running)"

# 21. 開始時に上限回数まで欠測が残る -> 直列
new_scenario admission-missing-always
touch "$SCEN/shanghai-3.probe-fail"
run_supervisor 2 CP_PLAN_ADMISSION_PROBE_ATTEMPTS=4
check "admission-always-missing: mode serial" "serial" "$(event_field mode)"
check "admission-always-missing: reason" "unhealthy-at-start:shanghai-3" "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "admission-always-missing: tried 4 rounds" "4" "$(admission_rounds shanghai-3)"
check "admission-always-missing: all success" "success,success,success" "$(all_status)"

# 22. Plan 中に lock を失う -> その CP は止めて failure (lock-lost)、他は続ける (spec §5.1/§5.3)
new_scenario lock-lost
echo 40 >"$SCEN/shanghai-1.ticks"
echo 40 >"$SCEN/shanghai-2.ticks"
echo 40 >"$SCEN/shanghai-3.ticks"
echo 0.5 >"$SCEN/shanghai-2.lock-drop-after"
run_supervisor 3
check "lock-lost: event" "shanghai-2" "$(event_field lock-lost)"
check "lock-lost: statuses" "success,failure,success" "$(all_status)"
check "lock-lost: shanghai-2 plan did not complete" "no" "$(grep -qx shanghai-2 "$SCEN/finished" && echo yes || echo no)"
check "lock-lost: supervisor exit 1" "1" "$SUP_RC"
left=0
for f in "$SCEN"/run/*.pid; do [ -e "$f" ] && kill -0 "$(cat "$f")" 2>/dev/null && left=$((left + 1)); done
check "lock-lost: no fake plan left" "0" "$left"

# 23. degrade で止めた CP は CP 上が静止 (quiet) してから再開 (spec §5.1/§5.3)
new_scenario degrade-quiet
echo 30 >"$SCEN/shanghai-1.ticks"
echo 30 >"$SCEN/shanghai-2.ticks"
echo 30 >"$SCEN/shanghai-3.ticks"
touch "$SCEN/shanghai-2.busy"
(
  sleep 1.0
  echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-3.probe"
  sleep 1.5
  rm -f "$SCEN/shanghai-3.probe"
  sleep 3.0
  date +%s%N >"$SCEN/busy-cleared"
  rm -f "$SCEN/shanghai-2.busy"
) &
run_supervisor 3
wait
cleared_rel=$(($(cat "$SCEN/busy-cleared") / 1000000 - $(event_field clock)))
check "degrade-quiet: degraded" "etcd-unhealthy:shanghai-3" "$(event_field degrade)"
check "degrade-quiet: shanghai-2 quiet after busy cleared" "yes" "$([ "$(ev_ms quiet shanghai-2)" -ge "$cleared_rel" ] && echo yes || echo no)"
check "degrade-quiet: resume shanghai-2 after quiet" "yes" "$([ "$(ev_ms resume shanghai-2)" -ge "$(ev_ms quiet shanghai-2)" ] && echo yes || echo no)"
check "degrade-quiet: shanghai-3 (stopped, idle) also quiet before resume" "yes" "$([ -n "$(ev_ms quiet shanghai-3)" ] && echo yes || echo no)"
check "degrade-quiet: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "degrade-quiet: all success" "success,success,success" "$(all_status)"

# 24. 止めた CP の静止がいつまでも確かめられない -> 再開しない。締め切りで cancelled
new_scenario quiet-wait-exceeded
echo 20 >"$SCEN/shanghai-1.ticks"
echo 20 >"$SCEN/shanghai-2.ticks"
echo 20 >"$SCEN/shanghai-3.ticks"
touch "$SCEN/shanghai-2.busy"
(
  sleep 0.8
  echo "etcd=false readyz=200 leader=0" >"$SCEN/shanghai-3.probe"
  sleep 1.2
  rm -f "$SCEN/shanghai-3.probe"
) &
run_supervisor 3 CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=1 CP_PLAN_DEADLINE_SECONDS=6
wait
check "quiet-never: no resume" "" "$(event_field resume)"
check "quiet-never: statuses" "success,cancelled,cancelled" "$(all_status)"
check "quiet-never: supervisor exit 1" "1" "$SUP_RC"

# 24b. 上限1で lock を失って止めた CP の静止を確かめるまで次の CP を始めない
new_scenario lock-lost-quiet
echo 40 >"$SCEN/shanghai-1.ticks"
echo 0.5 >"$SCEN/shanghai-1.lock-drop-after"
touch "$SCEN/shanghai-1.busy"
(
  sleep 2.5
  date +%s%N >"$SCEN/busy-cleared"
  rm -f "$SCEN/shanghai-1.busy"
) &
run_supervisor 1
wait
check "lock-lost-quiet: shanghai-1 failure" "failure" "$(status_of shanghai-1)"
check "lock-lost-quiet: shanghai-2 lock after shanghai-1 quiet" "yes" \
  "$([ "$(ev_ms lock-wait shanghai-2)" -ge "$(rel_ms "$(cat "$SCEN/busy-cleared")")" ] && echo yes || echo no)"
check "lock-lost-quiet: others success" "success,success" "$(status_of shanghai-2),$(status_of shanghai-3)"

# 25. 全体の締め切りを過ぎた -> 未完了の CP は止めて cancelled、全 CP の status が残る (spec §5.1/§5.3)
new_scenario deadline
echo 100 >"$SCEN/shanghai-1.ticks"
run_supervisor 1 CP_PLAN_DEADLINE_SECONDS=2
check "deadline: event" "deadline" "$(awk -F'\t' '$2=="deadline"{print $2; exit}' "$SCEN/state/events.tsv")"
check "deadline: statuses" "cancelled,cancelled,cancelled" "$(all_status)"
check "deadline: supervisor exit 1" "1" "$SUP_RC"
check "deadline: finished within a few seconds" "yes" "$([ "$(awk -F'\t' '$2=="end"{print $1}' "$SCEN/state/events.tsv")" -lt 6000 ] && echo yes || echo no)"
left=0
for f in "$SCEN"/run/*.pid; do [ -e "$f" ] && kill -0 "$(cat "$f")" 2>/dev/null && left=$((left + 1)); done
check "deadline: no fake plan left" "0" "$left"

# 26. 本物の lock スクリプト: lock を取っても CP 上にモジュール実行が残る間は ACQUIRED を返さない (spec §5.1)
# ssh と pgrep は偽物 (ssh は最後の引数をローカルの bash で実行、pgrep は $SCEN/pgrep-busy があれば「動いている」)
new_scenario lock-script-idle
mkdir -p "$SCEN/bin"
cat >"$SCEN/bin/ssh" <<'EOF'
#!/usr/bin/env bash
exec bash -c "${!#}"
EOF
cat >"$SCEN/bin/pgrep" <<'EOF'
#!/usr/bin/env bash
[ -f "$SCEN/pgrep-busy" ]
EOF
chmod +x "$SCEN/bin/ssh" "$SCEN/bin/pgrep"
lock_script() { # lock_script WAIT -> 背景で起動、pid を LSP に
  PATH="$SCEN/bin:$PATH" CP_PLAN_REMOTE_LOCK="$SCEN/remote.lock" CP_PLAN_LOCK_IDLE_POLL_SECONDS=0.2 CP_PLAN_LOCK_IDLE_STABLE_SECONDS=1.5 \
    setsid "$SCRIPT_DIR/ansible-plan-cp-lock.sh" shanghai-1 "$1" >"$SCEN/lock.out" 2>"$SCEN/lock.err" </dev/null &
  LSP=$!
}
touch "$SCEN/pgrep-busy"
lock_script 10
sleep 1.0
check "lock-script: no ACQUIRED while CP busy" "no" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
# 静止が 1.5秒続くまでは返さない。途中で1度動けば数え直す (lock を失った Plan の runner が止まるまでの次の task を見逃さない)
rm -f "$SCEN/pgrep-busy"
sleep 0.8
check "lock-script: no ACQUIRED before quiet is stable" "no" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
touch "$SCEN/pgrep-busy"
sleep 0.4
rm -f "$SCEN/pgrep-busy"
sleep 1.0
check "lock-script: busy blip restarts the quiet window" "no" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
sleep 1.5
check "lock-script: ACQUIRED after CP quiet" "yes" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
kill -TERM -- "-$LSP" 2>/dev/null
touch "$SCEN/pgrep-busy"
lock_script 1
sleep 2.5
check "lock-script: busy beyond wait -> no ACQUIRED" "no" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
check "lock-script: busy beyond wait -> lock released" "free" "$(flock -n "$SCEN/remote.lock" true && echo free || echo held)"
kill -TERM -- "-$LSP" 2>/dev/null

# 26b. 本物の run lock スクリプト: CP lock とは別のファイルで、CP 上が動いていても静止を待たずに取れる (spec §5.1 run lock)
touch "$SCEN/pgrep-busy"
(flock "$SCEN/remote.lock" sleep 3) &
sleep 0.2
PATH="$SCEN/bin:$PATH" CP_PLAN_REMOTE_LOCK="$SCEN/remote.lock" CP_PLAN_RUN_REMOTE_LOCK="$SCEN/run.lock" \
  setsid "$SCRIPT_DIR/ansible-plan-cp-run-lock.sh" shanghai-1 5 >"$SCEN/runlock.out" 2>"$SCEN/runlock.err" </dev/null &
RLP=$!
sleep 1.0
check "run-lock-script: ACQUIRED while CP busy and CP lock held" "yes" "$(grep -q ACQUIRED "$SCEN/runlock.out" && echo yes || echo no)"
check "run-lock-script: holds its own file" "held" "$(flock -n "$SCEN/run.lock" true && echo free || echo held)"
kill -TERM -- "-$RLP" 2>/dev/null
sleep 0.3
check "run-lock-script: released after kill" "free" "$(flock -n "$SCEN/run.lock" true && echo free || echo held)"
rm -f "$SCEN/pgrep-busy"
wait

# 26c. 本物の lock スクリプト: 保持中に SSH が切れたら、heartbeat の送信待ち (30秒) を待たずにすぐ終わる (spec §5.1)
# supervisor は lock スクリプトの終了で lock-lost を知るため。偽 ssh の pid を残して KILL で切断の代わりにする
cat >"$SCEN/bin/ssh" <<'EOF'
#!/usr/bin/env bash
echo $$ >"$SCEN/ssh.pid"
exec bash -c "${!#}"
EOF
rm -f "$SCEN/ssh.pid"
lock_script 5
for _ in $(seq 1 50); do
  grep -q ACQUIRED "$SCEN/lock.out" 2>/dev/null && break
  sleep 0.1
done
check "lock-script-ssh-drop: ACQUIRED" "yes" "$(grep -q ACQUIRED "$SCEN/lock.out" && echo yes || echo no)"
kill -KILL "$(cat "$SCEN/ssh.pid")" 2>/dev/null
gone=no
for _ in $(seq 1 20); do
  kill -0 "$LSP" 2>/dev/null || {
    gone=yes
    break
  }
  sleep 0.1
done
check "lock-script-ssh-drop: script exits within 2s of SSH end" "yes" "$gone"
kill -TERM -- "-$LSP" 2>/dev/null
pkill -f "$SCEN/remote.lock" 2>/dev/null
cat >"$SCEN/bin/ssh" <<'EOF'
#!/usr/bin/env bash
exec bash -c "${!#}"
EOF

# 27.lock を取った直後に Apply の run が見えたら、Plan を始めずに lock を外して未開始に戻す (spec §5.1 yield)
new_scenario recheck-after-lock
echo "apply-ansible-running:27" >"$SCEN/shanghai-2.conflict-on-acquire"
(
  while [ ! -f "$SCEN/conflict" ]; do sleep 0.05; done
  rm -f "$SCEN/shanghai-2.conflict-on-acquire"
  sleep 1.5
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 1
wait
check "recheck-after-lock: unlocked shanghai-2 for yield" "yield" \
  "$(awk -F'\t' '$2=="unlock" && $3=="shanghai-2"{print $4; exit}' "$SCEN/state/events.tsv")"
check "recheck-after-lock: shanghai-2 started only after apply cleared" "yes" \
  "$([ "$(ev_ms start shanghai-2)" -ge "$(rel_ms "$(cat "$SCEN/conflict-cleared")")" ] && echo yes || echo no)"
check "recheck-after-lock: all success" "success,success,success" "$(all_status)"

# 28. lock 待ち中に Apply の run が見えたら、lock 待ちを取りやめて未開始に戻す (yield)。消えてから取り直す
new_scenario yield-cancels-locking
# new_scenario の既定の lock 置き場 ($SCEN/locks) を直接使う
(flock "$SCEN/locks/shanghai-3.lock" sleep 3) &
sleep 0.2
(
  # run lock の取得で開始時刻がずれるため、shanghai-3 の lock 待ちが始まってから Apply を出す
  until grep -qP "\tlock-wait\tshanghai-3" "$SCEN/state/events.tsv" 2>/dev/null; do sleep 0.05; done
  sleep 0.3
  echo "apply-ansible-running:28" >"$SCEN/conflict"
  sleep 2.5
  date +%s%N >"$SCEN/conflict-cleared"
  rm -f "$SCEN/conflict"
) &
run_supervisor 3
wait
check "yield-cancels-locking: shanghai-3 lock wait cancelled" "yield" \
  "$(awk -F'\t' '$2=="unlock" && $3=="shanghai-3"{print $4; exit}' "$SCEN/state/events.tsv")"
check "yield-cancels-locking: shanghai-3 started after apply cleared" "yes" \
  "$([ "$(ev_ms start shanghai-3)" -ge "$(rel_ms "$(cat "$SCEN/conflict-cleared")")" ] && echo yes || echo no)"
check "yield-cancels-locking: all success" "success,success,success" "$(all_status)"

# 29. run lock は shanghai-1 -> 2 -> 3 の順に取り、取ってから開始判断 (spec §5.1 run lock)
new_scenario runlock-order
run_supervisor 3
check "runlock-order: order" "shanghai-1,shanghai-2,shanghai-3" "$(paste -sd, "$SCEN/runlock-order")"
check "runlock-order: run lock before mode" "yes" \
  "$([ -n "$(first_ms runlock)" ] && [ "$(first_ms mode)" -ge "$(awk -F"\t" '$2=="runlock"{t=$1} END{print t}' "$SCEN/state/events.tsv")" ] && echo yes || echo no)"
check "runlock-order: all success" "success,success,success" "$(all_status)"

# 30. run lock 待ち上限 -> 全 CP skip cp-plan-lock (Plan しない)
new_scenario runlock-timeout
(flock "$SCEN/locks/shanghai-2.run.lock" sleep 5) &
sleep 0.2
run_supervisor 3 CP_PLAN_LOCK_WAIT_SECONDS=1
check "runlock-timeout: skip records" "cp-plan-lock,cp-plan-lock,cp-plan-lock" \
  "$(for n in 1 2 3; do jq -r .playbook "$SCEN/out/shanghai-$n-cp-plan-lock.fmt.json" 2>/dev/null || echo none; done | paste -sd,)"
check "runlock-timeout: no plan ran" "0" "$(cat "$SCEN/finished" 2>/dev/null | wc -l | tr -d " ")"
check "runlock-timeout: statuses" "success,success,success" "$(all_status)"
wait

# 31. run lock を失う -> 未完了の CP をすべて止めて failure (run-lock-lost)
new_scenario runlock-lost
for n in 1 2 3; do echo 40 >"$SCEN/shanghai-$n.ticks"; done
echo 1.5 >"$SCEN/shanghai-2.runlock-drop-after"
run_supervisor 3
check "runlock-lost: event" "shanghai-2" "$(event_field run-lock-lost)"
check "runlock-lost: statuses" "failure,failure,failure" "$(all_status)"
check "runlock-lost: supervisor exit 1" "1" "$SUP_RC"
left=0
for f in "$SCEN"/run/*.pid; do [ -e "$f" ] && kill -0 "$(cat "$f")" 2>/dev/null && left=$((left + 1)); done
check "runlock-lost: no fake plan left" "0" "$left"

# 32. run lock を取れなかった CP は、後で届いてもその run では Plan しない (spec §5.1 fail-closed)
new_scenario runlock-unreachable-later
touch "$SCEN/shanghai-1.runlock-unreachable"
run_supervisor 3
check "runlock-unreachable-later: shanghai-1 plan never ran" "no" "$(grep -qx shanghai-1 "$SCEN/finished" 2>/dev/null && echo yes || echo no)"
check "runlock-unreachable-later: skip record" "ssh-connectivity" \
  "$(jq -r .playbook "$SCEN/out/shanghai-1-ssh-connectivity.fmt.json" 2>/dev/null)"
check "runlock-unreachable-later: unreachable count" "1" \
  "$(jq -r '.stats["shanghai-1"].unreachable' "$SCEN/out/shanghai-1-ssh-connectivity.fmt.json" 2>/dev/null)"
check "runlock-unreachable-later: others planned" "shanghai-2,shanghai-3" "$(sort "$SCEN/finished" 2>/dev/null | paste -sd,)"
check "runlock-unreachable-later: statuses" "success,success,success" "$(all_status)"

# 33. run lock の保持が過半数未満 -> CP を1台も Plan しない
new_scenario runlock-minority
touch "$SCEN/shanghai-2.runlock-unreachable" "$SCEN/shanghai-3.runlock-unreachable"
run_supervisor 3
check "runlock-minority: no plan ran" "0" "$(cat "$SCEN/finished" 2>/dev/null | wc -l | tr -d " ")"
check "runlock-minority: skip records" "cp-plan-lock,ssh-connectivity,ssh-connectivity" \
  "$(for n in 1 2 3; do for f in "$SCEN/out/shanghai-$n-"*.fmt.json; do [ -e "$f" ] && echo "$f"; done | sed 's/.*shanghai-[0-9]-\(.*\)\.fmt\.json/\1/'; done | paste -sd,)"
check "runlock-minority: statuses" "success,success,success" "$(all_status)"
check "runlock-minority: supervisor exit 0" "0" "$SUP_RC"

# 34. 2つの run で違う CP が run lock 不達 (A は 1・3、B は 2) -> 過半数を持つ B だけが Plan し、重ならない
LOCKDIR_OVERRIDE="$ROOT/shared-locks-q"
new_scenario quorum-a
SCEN_A="$SCEN"
new_scenario quorum-b
SCEN_B="$SCEN"
unset LOCKDIR_OVERRIDE
touch "$SCEN_A/shanghai-1.runlock-unreachable" "$SCEN_A/shanghai-3.runlock-unreachable" "$SCEN_B/shanghai-2.runlock-unreachable"
for s in "$SCEN_A" "$SCEN_B"; do for n in 1 2 3; do echo 8 >"$s/shanghai-$n.ticks"; done; done
: >"$ROOT/quorum-samples"
quorum_sampler() {
  while :; do
    local line=""
    for s in "$SCEN_A" "$SCEN_B"; do
      for f in "$s"/run/*.pid; do
        [ -e "$f" ] || continue
        local pid st
        pid=$(cat "$f" 2>/dev/null) || continue
        st=$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null) || continue
        [ -n "$st" ] && [ "$st" != T ] && line="$line $(basename "$s"):$(basename "$f" | cut -d. -f1)"
      done
    done
    echo "$line" >>"$ROOT/quorum-samples"
    sleep 0.05
  done
}
quorum_sampler &
QSP=$!
(
  SCEN="$SCEN_A"
  LOCKDIR="$ROOT/shared-locks-q"
  export SCEN LOCKDIR
  run_supervisor 3
) &
PA=$!
(
  SCEN="$SCEN_B"
  LOCKDIR="$ROOT/shared-locks-q"
  export SCEN LOCKDIR
  run_supervisor 3
) &
PB=$!
wait "$PA" "$PB"
kill "$QSP" 2>/dev/null
wait "$QSP" 2>/dev/null
SCEN="$SCEN_B"
check "quorum: plans of the two runs never at once" "no" \
  "$(grep -q "quorum-a:.*quorum-b:\|quorum-b:.*quorum-a:" "$ROOT/quorum-samples" && echo yes || echo no)"
check "quorum: run A (minority) planned nothing" "0" "$(cat "$SCEN_A/finished" 2>/dev/null | wc -l | tr -d " ")"
check "quorum: run B planned only its run-locked CPs" "shanghai-1,shanghai-3" "$(sort "$SCEN_B/finished" 2>/dev/null | paste -sd,)"

# 35. 並列中に leader metrics が2回続けて読めない -> degrade (監視欠測)
new_scenario degrade-leader-missing
for n in 1 2 3; do echo 25 >"$SCEN/shanghai-$n.ticks"; done
(
  sleep 1.0
  echo "etcd=true readyz=200 leader=missing" >"$SCEN/shanghai-2.probe"
) &
run_supervisor 3
check "degrade-leader-missing: reason" "leader-missing:shanghai-2" "$(event_field degrade)"
check "degrade-leader-missing: <=1 running after degrade" "1" "$(max_running_after_degrade)"
wait

# 36. 開始判断で leader metrics が読めない CP は健全とみなさない -> 直列
new_scenario admission-leader-missing
echo "etcd=true readyz=200 leader=missing" >"$SCEN/shanghai-1.probe"
run_supervisor 3 CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=1
check "admission-leader-missing: mode" "serial" "$(event_field mode)"
check "admission-leader-missing: reason" "unhealthy-at-start:shanghai-1" \
  "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"

# 37. 形の合わない probe 行は欠測 -> 2回続けば degrade (probe-missing)
new_scenario degrade-malformed
for n in 1 2 3; do echo 25 >"$SCEN/shanghai-$n.ticks"; done
(
  sleep 1.0
  echo "etcd=true readyz=200" >"$SCEN/shanghai-3.probe"
) &
run_supervisor 3
check "degrade-malformed: reason" "probe-missing:shanghai-3" "$(event_field degrade)"
wait

# 38. 1回目に leader を読めた後の leader=skip は直近の結果を引き継ぐ -> 並列のまま
new_scenario leader-skip
for n in 1 2 3; do
  echo "etcd=true readyz=200 leader=0" >"$SCEN/shanghai-$n.probe-seq"
  echo "etcd=true readyz=200 leader=skip" >"$SCEN/shanghai-$n.probe"
done
run_supervisor 3
check "leader-skip: mode is parallel" "parallel" "$(event_field mode)"
check "leader-skip: no degrade" "" "$(event_field degrade)"
check "leader-skip: all success" "success,success,success" "$(all_status)"

# 38b. leader を一度も読めない (skip だけ) CP は健全とみなさない -> 上限回数まで確かめて直列 (spec §5.1)
new_scenario leader-never-read
for n in 1 2 3; do echo "etcd=true readyz=200 leader=skip" >"$SCEN/shanghai-$n.probe"; done
run_supervisor 3 CP_PLAN_ADMISSION_PROBE_ATTEMPTS=3
check "leader-never-read: mode serial" "serial" "$(event_field mode)"
check "leader-never-read: reason" "unhealthy-at-start:shanghai-1,shanghai-2,shanghai-3" \
  "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "leader-never-read: tried 3 rounds" "3" "$(admission_rounds shanghai-1)"
check "leader-never-read: one at a time" "1" "$(max_running)"

# 38c. leader 欠測で degrade した後、skip だけの回では健全に戻らない -> 再開は健全待ち超え (spec §5.1)
new_scenario leader-missing-then-skip
for n in 1 2 3; do echo 25 >"$SCEN/shanghai-$n.ticks"; done
(
  sleep 1.0
  echo "etcd=true readyz=200 leader=missing" >"$SCEN/shanghai-2.probe"
  while ! grep -q degrade "$SCEN/state/events.tsv" 2>/dev/null; do sleep 0.1; done
  echo "etcd=true readyz=200 leader=skip" >"$SCEN/shanghai-2.probe"
) &
run_supervisor 3 CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=3
check "leader-missing-then-skip: degraded" "leader-missing:shanghai-2" "$(event_field degrade)"
check "leader-missing-then-skip: never resumed as healthy" "no" \
  "$(awk -F'\t' '$2=="resume" && $4=="healthy"{f=1} END{print f?"yes":"no"}' "$SCEN/state/events.tsv")"
check "leader-missing-then-skip: resumed after health wait" "yes" \
  "$(awk -F'\t' '$2=="resume" && $4=="health-wait-exceeded"{f=1} END{print f?"yes":"no"}' "$SCEN/state/events.tsv")"
check "leader-missing-then-skip: all success" "success,success,success" "$(all_status)"
wait

# 18. 上限の値が不正 -> 直列にする (安全側)
new_scenario bad-max
run_supervisor 7
check "bad-max: serial" "serial" "$(event_field mode)"

echo
echo "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
