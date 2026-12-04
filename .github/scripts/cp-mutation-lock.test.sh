#!/usr/bin/env bash
# BOXP-855: cp-mutation-lock.sh (Apply/Upgrade の job が CP 3台の Plan lock を取る) の振る舞いテスト。
# 期待値は Obsidian の現行仕様 Projects/arch-ansible-plan/spec.md §5.1・§5.3 から作っている
# (実装の出力を写したものではない)。CP 上の lock は本物の flock をローカルファイルで取る偽物に差し替える。
set -uo pipefail
trap "" PIPE

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOCKER="$SCRIPT_DIR/cp-mutation-lock.sh"
ROOT="$(mktemp -d)"
trap 'pkill -P $$ 2>/dev/null; rm -rf "$ROOT"' EXIT

PASS=0
FAIL=0
check() { # check NAME EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then
    echo "ok   $1"
    PASS=$((PASS + 1))
  else
    echo "FAIL $1 (expected '$2', got '$3')"
    FAIL=$((FAIL + 1))
  fi
}

FAKES="$ROOT/fakes"
mkdir -p "$FAKES"
# 偽 lock (ansible-plan-cp-lock.sh と同じ約束): 取れたら ACQUIRED を出して kill まで保持。
#   $SCEN/<node>.unreachable-count に N があれば最初の N 回は UNREACHABLE (exit 2)。
#   $SCEN/<node>.busy があれば取った後 BUSY で終わる (CP 上のモジュールが待ち上限まで残った)。
cat >"$FAKES/lock.sh" <<'EOF2'
#!/usr/bin/env bash
node="$1"; wait="$2"
echo "$wait" >>"$SCEN/$node.waits"
k=$(($(cat "$SCEN/$node.attempts" 2>/dev/null || echo 0) + 1))
echo "$k" >"$SCEN/$node.attempts"
if [ "$k" -le "$(cat "$SCEN/$node.unreachable-count" 2>/dev/null || echo 0)" ]; then echo UNREACHABLE; exit 2; fi
(while sleep 1 && echo hb; do :; done) |
  flock -w "$wait" "$LOCKDIR/$node.lock" bash -c '[ -f "$SCEN/$0.busy" ] && { echo BUSY >&2; exit 3; }; echo ACQUIRED; while IFS= read -r -t 120 _; do :; done' "$node"
EOF2
chmod +x "$FAKES/lock.sh"

new_scenario() {
  SCEN="$ROOT/$1"
  LOCKDIR="$SCEN/locks"
  mkdir -p "$SCEN" "$LOCKDIR"
  export SCEN LOCKDIR
}
locker() { # locker SUBCOMMAND [extra env...]
  local sub="$1"
  shift
  env CP_MUTATION_LOCK_STATE_DIR="$SCEN/state" \
    CP_MUTATION_LOCK_CMD="$FAKES/lock.sh" \
    CP_MUTATION_LOCK_WAIT_SECONDS=10 \
    CP_MUTATION_LOCK_POLL_SECONDS=0.1 \
    CP_MUTATION_LOCK_RETRY_SLEEP_SECONDS=0.1 \
    CP_MUTATION_LOCK_SSH_CONFIG="$SCEN/ssh_config" \
    "$@" "$LOCKER" "$sub" >>"$SCEN/out" 2>&1
}
held() { # held NODE -> held|free
  if flock -n "$LOCKDIR/$1.lock" true; then echo free; else echo held; fi
}
all_held() { echo "$(held shanghai-1),$(held shanghai-2),$(held shanghai-3)"; }

# 1. 3台とも空き -> 3台とも取って 0。release で全部外れる
new_scenario all-free
locker acquire
check "all-free: acquire exit 0" "0" "$?"
check "all-free: all three held" "held,held,held" "$(all_held)"
locker check
check "all-free: check exit 0" "0" "$?"
locker release
check "all-free: release exit 0" "0" "$?"
sleep 0.3
check "all-free: all free after release" "free,free,free" "$(all_held)"

# 2. shanghai-2 を Plan が持っている -> shanghai-1 を持ったまま待ち、外れたら 2・3 を取る (決まった順)
new_scenario wait-in-order
(flock "$LOCKDIR/shanghai-2.lock" sleep 1.5) &
sleep 0.2
locker acquire &
APID=$!
sleep 0.7
check "wait-in-order: shanghai-1 held while waiting for shanghai-2" "held" "$(held shanghai-1)"
check "wait-in-order: shanghai-3 not taken before shanghai-2" "no" "$([ -f "$SCEN/shanghai-3.attempts" ] && echo yes || echo no)"
wait "$APID"
check "wait-in-order: acquire exit 0" "0" "$?"
check "wait-in-order: all three held" "held,held,held" "$(all_held)"
locker release
wait

# 3. 合計の待ち上限を超えた -> 取った lock を外して非0 (何も適用させない)
new_scenario total-timeout
(flock "$LOCKDIR/shanghai-3.lock" sleep 4) &
sleep 0.2
locker acquire CP_MUTATION_LOCK_WAIT_SECONDS=1.5
check "total-timeout: acquire exit non-zero" "1" "$?"
sleep 0.3
check "total-timeout: shanghai-1/2 released" "free,free" "$(held shanghai-1),$(held shanghai-2)"
check "total-timeout: error annotation" "yes" "$(grep -q '::error::' "$SCEN/out" && echo yes || echo no)"
wait

# 3b. 待ちの上限は合計: 後の CP には残り時間だけを渡す
new_scenario remaining-wait
(flock "$LOCKDIR/shanghai-1.lock" sleep 1.2) &
sleep 0.1
locker acquire CP_MUTATION_LOCK_WAIT_SECONDS=5
check "remaining-wait: acquire exit 0" "0" "$?"
check "remaining-wait: shanghai-3 got less than the total" "yes" \
  "$(awk '{exit !($1 < 5)}' "$SCEN/shanghai-3.waits" && echo yes || echo no)"
locker release
wait

# 4. shanghai-2 が SSH 不達のまま -> 3回試して、取った shanghai-1 を外し、非0 (何も適用させない。
#    別 runner の Plan からは届いて lock を持っているかもしれないので lock なしで進まない。spec §5.1)
new_scenario unreachable
echo 99 >"$SCEN/shanghai-2.unreachable-count"
locker acquire
check "unreachable: acquire exit non-zero" "1" "$?"
check "unreachable: tried 3 times" "3" "$(cat "$SCEN/shanghai-2.attempts")"
check "unreachable: error annotation" "yes" "$(grep -q '::error::.*shanghai-2' "$SCEN/out" && echo yes || echo no)"
check "unreachable: shanghai-3 not attempted" "no" "$([ -f "$SCEN/shanghai-3.attempts" ] && echo yes || echo no)"
sleep 0.3
check "unreachable: all free (shanghai-1 released)" "free,free,free" "$(all_held)"
locker check
check "unreachable: check fails after failed acquire" "1" "$?"
locker release

# 4b. 1回目だけ不達 -> 取り直して3台とも取る
new_scenario unreachable-once
echo 1 >"$SCEN/shanghai-2.unreachable-count"
locker acquire
check "unreachable-once: acquire exit 0" "0" "$?"
check "unreachable-once: all three held" "held,held,held" "$(all_held)"
locker release

# 5. lock は取れたが CP 上のモジュールが残り続けた (BUSY) -> 取った lock を外して非0
new_scenario busy
touch "$SCEN/shanghai-3.busy"
locker acquire
check "busy: acquire exit non-zero" "1" "$?"
sleep 0.3
check "busy: all free" "free,free,free" "$(all_held)"

# 6. 取った後に shanghai-2 の保持が切れた -> check は非0 (変更 step の前に止める)
new_scenario lost
locker acquire
# 保持の SSH セッションが終わった代わりに、shanghai-2 の保持プロセス (グループ) を終わらせる
kill -TERM -- "-$(cat "$SCEN/state/shanghai-2.pid")" 2>/dev/null
sleep 0.5
locker check
check "lost: check exit non-zero" "1" "$?"
check "lost: error names shanghai-2" "yes" "$(grep -q '::error::.*shanghai-2' "$SCEN/out" && echo yes || echo no)"
locker release
check "lost: release exit 0 (warning only)" "0" "$?"
check "lost: release warns about shanghai-2" "yes" "$(grep -q '::warning::.*shanghai-2' "$SCEN/out" && echo yes || echo no)"

# 7. acquire をしていない (前の step が失敗した) -> release は何もせず 0
new_scenario release-only
locker release
check "release-only: exit 0" "0" "$?"

# 8. SSH config: 他の CP の Host を足す (bastion 経由)。既にあるものは重ねない
new_scenario ssh-config
printf 'Host bastion\n  HostName bastion.example\n\nHost 192.168.10.103\n  HostName 192.168.10.103\n' >"$SCEN/ssh_config"
locker acquire
check "ssh-config: missing CP hosts added" "1,1,1" \
  "$(for ip in 192.168.10.102 192.168.10.103 192.168.10.104; do grep -c "^Host $ip\$" "$SCEN/ssh_config"; done | paste -sd,)"
check "ssh-config: added hosts use bastion" "2" "$(grep -c 'ProxyJump bastion' "$SCEN/ssh_config")"
locker release

# 9. 前提 (spec §5.1): lock を取る job は1つの run の中で同時に動かない。
#    matrix なら max-parallel: 1、後ろの job は前の lock を取る job をすべて needs に持つ。
#    WORKFLOW_DIR で読む場所を差し替えられる (違反した写しで失敗することの確認用)。
WF_DIR="${CP_MUTATION_LOCK_TEST_WORKFLOW_DIR:-$SCRIPT_DIR/../workflows}"
lock_jobs() { # lock_jobs FILE -> "name|matrix|max-parallel|needs" (cp-mutation-lock.sh acquire を含む job のみ)
  awk '
    function flush() { if (name != "" && a) print name "|" m "|" mp "|" nd }
    /^jobs:/ { in_jobs = 1; next }
    in_jobs && /^  [A-Za-z0-9_-]+:[[:space:]]*$/ { flush(); name = $1; sub(":", "", name); m = 0; mp = ""; a = 0; nd = ""; next }
    in_jobs && name != "" {
      if ($0 ~ /^      matrix:/) m = 1
      if ($0 ~ /^      max-parallel:/) mp = $2
      if ($0 ~ /cp-mutation-lock\.sh acquire/) a = 1
      if ($0 ~ /^    needs:/) { nd = $0; sub(/^    needs:[[:space:]]*/, "", nd); gsub(/[][ ]/, "", nd) }
    }
    END { flush() }
  ' "$1"
}
lock_jobs_violations() { # lock_jobs_violations FILE -> 違反の一覧 (無ければ空)
  local prev=() name m mp nd p
  while IFS='|' read -r name m mp nd; do
    [ "$m" = 1 ] && [ "$mp" != 1 ] && echo "$name: matrix without max-parallel: 1"
    for p in "${prev[@]}"; do
      case ",$nd," in *",$p,"*) ;; *) echo "$name: does not need $p" ;; esac
    done
    prev+=("$name")
  done < <(lock_jobs "$1")
}
for wf in apply-ansible.yml upgrade-k8s.yml worker-hwe-kernel.yml; do
  check "serial-jobs: $wf has lock-taking jobs" "yes" "$([ -n "$(lock_jobs "$WF_DIR/$wf")" ] && echo yes || echo no)"
  check "serial-jobs: $wf lock-taking jobs never overlap" "" "$(lock_jobs_violations "$WF_DIR/$wf" | paste -sd';' -)"
done

# 10. 前提 (spec §5.1、BOXP-920 codex P0): lock を取る workflow はすべて
#     (a) acquire の後、最初の変更 step (ansible-playbook) の直前に check を置く (保持を失っていれば何も変えない)
#     (b) Plan 側の競合検索 (ansible-plan-cp-conflicts.sh) の対象に入っている (変更中に lock を失っても Plan が譲る)
CONFLICTS="${CP_MUTATION_LOCK_TEST_CONFLICTS:-$SCRIPT_DIR/ansible-plan-cp-conflicts.sh}"
check_before_playbook() { # FILE -> 違反の一覧 (acquire の後、check を挟まずに ansible-playbook が来たら出す)
  awk '
    /cp-mutation-lock\.sh acquire/ { armed = 1; checked = 0; next }
    /cp-mutation-lock\.sh check/ { checked = 1; next }
    /cp-mutation-lock\.sh release/ { armed = 0; next }
    armed && /ansible-playbook/ && !checked { print FILENAME ":" NR ": ansible-playbook without a preceding check" }
  ' "$1"
}
conflict_wfs=$(sed -n 's/^for wf in \(.*\); do$/\1/p' "$CONFLICTS" | head -1)
for f in "$WF_DIR"/*.yml; do
  grep -q 'cp-mutation-lock\.sh acquire' "$f" || continue
  wf=$(basename "$f")
  check "check-before-change: $wf" "" "$(check_before_playbook "$f" | paste -sd';' -)"
  check "plan-conflicts-list: $wf" "yes" "$(case " $conflict_wfs " in *" $wf "*) echo yes ;; *) echo no ;; esac)"
done

echo
echo "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
