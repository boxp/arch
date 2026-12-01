#!/usr/bin/env bash
# BOXP-855: CP Plan の helper が共有する設定。source して使う。
# shellcheck disable=SC2034
CP_PLAN_DEFAULT_NODE_IPS='{"shanghai-1":"192.168.10.102","shanghai-2":"192.168.10.103","shanghai-3":"192.168.10.104"}'
CP_PLAN_NODE_IPS="${NODE_IPS:-$CP_PLAN_DEFAULT_NODE_IPS}"
cp_plan_node_ip() {
  local ip
  ip=$(jq -r --arg n "$1" '.[$n] // empty' <<<"$CP_PLAN_NODE_IPS")
  if [ -z "$ip" ]; then
    echo "unknown node: $1" >&2
    return 1
  fi
  echo "$ip"
}
# CP 上の lock。/run/lock は tmpfs (再起動で消える) で誰でも作れる。
CP_PLAN_REMOTE_LOCK="${CP_PLAN_REMOTE_LOCK:-/run/lock/boxp-ansible-plan.lock}"
