#!/usr/bin/env bash
# BOXP-855: degrade で止めた CP 上で ansible のモジュールがまだ動いているかを見る (spec §5.1 静止確認)。
#   usage: ansible-plan-cp-idle.sh NODE
#   exit: 0 = 静止 (モジュール実行なし)、1 = 動いている、それ以外 = 確認できない (動いているとみなす)
# CP の play は become: true で pipelining なので、モジュール実行中は
# "sudo ... /bin/sh -c echo BECOME-SUCCESS-<id> ; /usr/bin/python3" が残る。
# pattern を [B] で書き、この確認コマンド自身には当たらないようにする。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ansible-plan-cp-common.sh disable=SC1091
source "$SCRIPT_DIR/ansible-plan-cp-common.sh"

node="$1"
ip=$(cp_plan_node_ip "$node") || exit 2
ctl_dir="${CP_PLAN_SSH_CONTROL_DIR:-/tmp/cp-plan-ssh}"
mkdir -p "$ctl_dir"

out=$(ssh -o ControlMaster=auto -o "ControlPath=$ctl_dir/%C" -o ControlPersist=900 \
  -o ConnectTimeout=5 -o BatchMode=yes "$ip" \
  'if pgrep -f "[B]ECOME-SUCCESS-" >/dev/null; then echo busy; else echo idle; fi' </dev/null) || exit 2
case "$out" in
  idle) exit 0 ;;
  busy) exit 1 ;;
  *) exit 2 ;;
esac
