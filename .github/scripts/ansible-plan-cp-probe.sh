#!/usr/bin/env bash
# BOXP-855: CP の健全性を1行で返す (spec §5.1)。
#   usage: ansible-plan-cp-probe.sh NODE
#   stdout: "etcd=true|false readyz=<HTTP code> leader=<etcd_server_leader_changes_seen_total|skip|missing>"
#   leader は取らない回が skip、取って読めなかった回が missing (supervisor は数値と skip 以外を「読めない」と数える)。
# etcd /health は quorum を要する読み取り (etcd_health_gate.yml と同じ metrics port 2381)。
# /readyz は system:public-info-viewer により未認証で読める (apiserver_goaway.yml)。
# leader change の metrics は応答が大きいので5回に1回だけ取る。SSH は ControlMaster で使い回す。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ansible-plan-cp-common.sh disable=SC1091
source "$SCRIPT_DIR/ansible-plan-cp-common.sh"

node="$1"
ip=$(cp_plan_node_ip "$node") || exit 1
ctl_dir="${CP_PLAN_SSH_CONTROL_DIR:-/tmp/cp-plan-ssh}"
mkdir -p "$ctl_dir"
counter_file="$ctl_dir/$node.count"
count=$(cat "$counter_file" 2>/dev/null || echo 0)
echo $((count + 1)) >"$counter_file"
want_leader=0
[ $((count % 5)) -eq 0 ] && want_leader=1

# shellcheck disable=SC2016 # remote 側で展開する
remote='h=$(curl -s -m 2 http://127.0.0.1:2381/health 2>/dev/null)
case "$h" in *"\"health\":\"true\""*) e=true ;; *) e=false ;; esac
r=$(curl -sk -o /dev/null -w "%{http_code}" -m 2 https://127.0.0.1:6443/readyz 2>/dev/null)
l=skip
if [ "'"$want_leader"'" = 1 ]; then
  l=$(curl -s -m 2 http://127.0.0.1:2381/metrics 2>/dev/null | awk "/^etcd_server_leader_changes_seen_total /{print \$2; exit}")
  case "$l" in [0-9]*) ;; *) l=missing ;; esac
fi
echo "etcd=$e readyz=${r:-000} leader=${l:-missing}"'
exec ssh -o ControlMaster=auto -o "ControlPath=$ctl_dir/%C" -o ControlPersist=900 \
  -o ConnectTimeout=5 -o BatchMode=yes "$ip" "$remote" </dev/null
