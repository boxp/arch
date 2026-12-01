#!/usr/bin/env bash
# BOXP-855: CP 上の Plan lock を取り、kill されるまで保持する (spec §5.1)。
#   usage: ansible-plan-cp-lock.sh NODE WAIT_SECONDS
#   stdout: 取れたら "ACQUIRED"。SSH 不達なら "UNREACHABLE" を出して 2 で終わる。
#   lock 待ちが WAIT_SECONDS を超えたら flock が 1 で終わる。
#   lock を取った後、CP 上に ansible のモジュール実行 (BECOME-SUCCESS- のプロセス) が残っていれば
#   無くなるまで待ってから ACQUIRED を出す。前の保持者が lock を失って runner 側だけ止められ、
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
# pattern を [B] で書き、この待ち自身のコマンド行には当たらないようにする
# shellcheck disable=SC2016 # remote 側で展開する
held='w=$(date +%s); while pgrep -f "[B]ECOME-SUCCESS-" >/dev/null; do if [ $(($(date +%s) - w)) -ge "$1" ]; then echo BUSY >&2; exit 3; fi; sleep "$2"; done; echo ACQUIRED; while IFS= read -r -t 120 _; do :; done'
remote="exec flock -w $wait_seconds $CP_PLAN_REMOTE_LOCK bash -c '$held' _ $wait_seconds $poll"
# SIGPIPE が無視される環境 (GitHub Actions など) でも、相手が終われば書き込み失敗で止まるようにする
(while sleep 30 && echo hb; do :; done) |
  ssh -o ConnectTimeout=60 -o BatchMode=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=4 "$ip" "$remote"
