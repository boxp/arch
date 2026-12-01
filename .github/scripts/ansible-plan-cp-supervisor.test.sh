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
  flock -w "$wait" "$LOCKDIR/$node.lock" bash -c 'echo ACQUIRED; while IFS= read -r -t 120 _; do :; done'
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

# 4. 開始時に Apply の run がある -> 直列で開始
new_scenario apply-at-start
echo "apply-running:123" >"$SCEN/conflict"
run_supervisor 3
check "apply-at-start: mode serial" "serial" "$(event_field mode)"
check "apply-at-start: reason recorded" "conflict:apply-running:123" "$(awk -F'\t' '$2=="mode"{print $4; exit}' "$SCEN/state/events.tsv")"
check "apply-at-start: one at a time" "1" "$(max_running)"
check "apply-at-start: all success" "success,success,success" "$(all_status)"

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

# 9. 途中で Apply の run が現れる -> degrade
new_scenario degrade-conflict
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  echo "apply-running:9" >"$SCEN/conflict"
) &
run_supervisor 3
check "degrade-conflict: reason" "conflict:apply-running:9" "$(event_field degrade)"
check "degrade-conflict: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "degrade-conflict: all success" "success,success,success" "$(all_status)"

# 10. GitHub API が2回続けて読めない -> degrade (欠測)
new_scenario degrade-api
echo 25 >"$SCEN/shanghai-1.ticks"
echo 25 >"$SCEN/shanghai-2.ticks"
echo 25 >"$SCEN/shanghai-3.ticks"
(
  sleep 1.0
  touch "$SCEN/conflict-fail"
) &
run_supervisor 3
check "degrade-api: reason" "conflict-check-missing" "$(event_field degrade)"
check "degrade-api: <=1 running after degrade" "1" "$(max_running_after_degrade)"

# 11. 開始時に GitHub API が読めない -> 直列で開始
new_scenario api-at-start
touch "$SCEN/conflict-fail"
run_supervisor 3
check "api-at-start: serial" "serial" "$(event_field mode)"
check "api-at-start: one at a time" "1" "$(max_running)"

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

# 15. 2つの run が同時 (別 PR) -> 同じ CP に同時に2本は走らない、合計は3以下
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
        [ -n "$st" ] && [ "$st" != T ] && line="$line $(basename "$f" | cut -d. -f1)"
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
check "cross-run: same CP never twice at once" "1" \
  "$(awk '{delete c; for(i=1;i<=NF;i++){c[$i]++; if(c[$i]>m)m=c[$i]}} END{print m+0}' "$ROOT/cross-run/samples")"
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
ev_ms() { awk -F'\t' -v e="$1" -v n="$2" '$2==e && $3==n{print $1; exit}' "$SCEN/state/events.tsv"; }
cleared_rel=$(($(cat "$SCEN/busy-cleared") / 1000000 - $(event_field clock)))
check "degrade-quiet: degraded" "etcd-unhealthy:shanghai-3" "$(event_field degrade)"
check "degrade-quiet: shanghai-2 quiet after busy cleared" "yes" "$([ "$(ev_ms quiet shanghai-2)" -ge "$cleared_rel" ] && echo yes || echo no)"
check "degrade-quiet: resume shanghai-2 after quiet" "yes" "$([ "$(ev_ms resume shanghai-2)" -ge "$(ev_ms quiet shanghai-2)" ] && echo yes || echo no)"
check "degrade-quiet: shanghai-3 (stopped, idle) also quiet before resume" "yes" "$([ -n "$(ev_ms quiet shanghai-3)" ] && echo yes || echo no)"
check "degrade-quiet: <=1 running after degrade" "1" "$(max_running_after_degrade)"
check "degrade-quiet: all success" "success,success,success" "$(all_status)"

# 24. 止めた CP の静止がいつまでも確かめられない -> 待ち上限で警告して進む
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
run_supervisor 3 CP_PLAN_RESUME_HEALTH_WAIT_SECONDS=2
wait
check "quiet-wait-exceeded: resume reason" "quiet-wait-exceeded" \
  "$(awk -F'\t' '$2=="resume" && $3=="shanghai-2"{print $4; exit}' "$SCEN/state/events.tsv")"
check "quiet-wait-exceeded: all success" "success,success,success" "$(all_status)"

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

# 18. 上限の値が不正 -> 直列にする (安全側)
new_scenario bad-max
run_supervisor 7
check "bad-max: serial" "serial" "$(event_field mode)"

echo
echo "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
