#!/usr/bin/env bash
# BOXP-855: CP 上の Plan lock を取り、kill されるまで保持する (spec §5.1)。
#   usage: ansible-plan-cp-lock.sh NODE WAIT_SECONDS
#   stdout: 取れたら "ACQUIRED"。SSH 不達なら "UNREACHABLE" を出して 2 で終わる。
#   lock 待ちが WAIT_SECONDS を超えたら flock が 1 で終わる。
#   lock を取った後、CP 上に ansible のモジュール実行 (BECOME-SUCCESS- のプロセス) が無い状態が
#   CP_PLAN_LOCK_IDLE_STABLE_SECONDS (既定 15秒) 続くのを待ってから ACQUIRED を出す (途中で動けば数え直す)。
#   続けて確かめるのは、lock を失った Plan の runner が supervisor に止められるまで (最大 数秒) に
#   次の task を始めても見逃さないため。前の保持者が lock を失って runner 側だけ止められ、
#   CP 上のモジュールがまだ動いている場合に重ならないため (spec §5.1)。
#   この待ちも WAIT_SECONDS が上限で、超えたら BUSY を stderr に出して 3 で終わる (lock は外れる)。
# 保持側 (CP) は runner からの heartbeat (30秒ごと) が 120秒途切れたら終わり、lock が外れる。
# runner が無通知で消えても lock は残り続けない (BOXP-845 evidence §5 T4a)。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ansible-plan-cp-common.sh disable=SC1091
source "$SCRIPT_DIR/ansible-plan-cp-common.sh"

node="$1"
wait_seconds="$2"
ip=$(cp_plan_node_ip "$node") || exit 2

if ! ssh -o ConnectTimeout=60 -o BatchMode=yes "$ip" true </dev/null; then
  echo UNREACHABLE
  exit 2
fi

poll="${CP_PLAN_LOCK_IDLE_POLL_SECONDS:-2}"
stable_ms=$(awk -v s="${CP_PLAN_LOCK_IDLE_STABLE_SECONDS:-15}" 'BEGIN{printf "%d", s * 1000}')
# pattern を [B] で書き、この待ち自身のコマンド行には当たらないようにする
# shellcheck disable=SC2016 # remote 側で展開する
# 時刻は ms。$1=待ち上限(秒) $2=確認間隔(秒) $3=静止を続けて確かめる長さ(ms)
held='ms() { local t; t=$(date +%s%N); echo $((t / 1000000)); }; w=$(ms); q=""; while :; do n=$(ms); if pgrep -f "[B]ECOME-SUCCESS-" >/dev/null; then q=""; else [ -z "$q" ] && q=$n; [ $((n - q)) -ge "$3" ] && break; fi; if [ $((n - w)) -ge $(($1 * 1000)) ]; then echo BUSY >&2; exit 3; fi; sleep "$2"; done; echo ACQUIRED; while IFS= read -r -t 120 _; do :; done'
# run lock (ansible-plan-cp-run-lock.sh) は静止を待たずにすぐ ACQUIRED
if [ "${CP_PLAN_LOCK_IDLE_CHECK:-1}" = 0 ]; then
  held='echo ACQUIRED; while IFS= read -r -t 120 _; do :; done'
fi
remote="exec flock -w $wait_seconds $CP_PLAN_REMOTE_LOCK bash -c '$held' _ $wait_seconds $poll $stable_ms"
# heartbeat はプロセス置換で送り、待つのは ssh だけにする。パイプラインだと SSH が切れても
# heartbeat 側の sleep (最大30秒) が終わるまでこのスクリプトが終わらず、supervisor の lock-lost 検知が
# 遅れて、その間に別 run が lock を取れてしまう (spec §5.1、2026-12-01 codex P1)。
# sleep の stdout は heartbeat のパイプにつながず、heartbeat を kill したらパイプがすぐ閉じるようにする。
# SIGPIPE が無視される環境 (GitHub Actions など) でも、相手が終われば書き込み失敗で止まる。
exec 3< <(while sleep 30 >/dev/null 2>&1 && echo hb; do :; done)
hb_pid=$!
ssh -o ConnectTimeout=60 -o BatchMode=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=4 "$ip" "$remote" <&3
rc=$?
exec 3<&-
kill "$hb_pid" 2>/dev/null
exit "$rc"
