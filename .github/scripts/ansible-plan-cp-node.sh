#!/usr/bin/env bash
# BOXP-855: lock を取った後の、1台の control plane の Plan 本体 (supervisor から呼ばれる)。
# 中身は plan-ansible-node.yml の CP 用 step (BOXP-225 P2 の MemAvailable 確認と check + diff) と同じ。
#   usage: ansible-plan-cp-node.sh NODE   (リポジトリ直下で実行。ansible/.venv は準備済みであること)
#   exit: 0 = 結果あり (変更の有無を問わない) または名前付き skip、非0 = 要確認の失敗
# 出力は ansible/plan_outputs/ (CP_PLAN_OUTPUT_DIR) に node ごとのファイル名で書くので並列でも衝突しない。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ansible-plan-cp-common.sh disable=SC1091
source "$SCRIPT_DIR/ansible-plan-cp-common.sh"

NODE="$1"
NODE_IP=$(cp_plan_node_ip "$NODE") || exit 1
OUT="${CP_PLAN_OUTPUT_DIR:-ansible/plan_outputs}"
MIN_MIB="${CP_PLAN_MIN_MEMAVAILABLE_MIB:-600}"
WAIT_SECONDS="${CP_PLAN_HEADROOM_WAIT_SECONDS:-300}"
POLL_SECONDS="${CP_PLAN_HEADROOM_POLL_SECONDS:-30}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"

# ---- BOXP-225 P2: MemAvailable の余力 (plan-ansible-node.yml と同じ待ち方) ----
MIN_KIB=$((MIN_MIB * 1024))
START=$SECONDS
DEADLINE=$((SECONDS + WAIT_SECONDS))
LAST_MIB="unknown"
PROCEED=false
while :; do
  if [ "$SECONDS" -gt "$START" ] && [ "$SECONDS" -ge "$DEADLINE" ]; then break; fi
  PROBE_TIMEOUT=$((DEADLINE - SECONDS))
  if [ "$PROBE_TIMEOUT" -gt 60 ]; then PROBE_TIMEOUT=60; fi
  if [ "$PROBE_TIMEOUT" -lt 1 ]; then PROBE_TIMEOUT=1; fi
  AVAIL_KIB=$(timeout "$PROBE_TIMEOUT" ssh -o ConnectTimeout=30 "${NODE_IP}" "awk '/^MemAvailable:/ {print \$2}' /proc/meminfo" </dev/null 2>/dev/null || echo "")
  if [[ "$AVAIL_KIB" =~ ^[0-9]+$ ]]; then
    LAST_MIB=$((AVAIL_KIB / 1024))
    if [ "$AVAIL_KIB" -ge "$MIN_KIB" ]; then
      echo "${NODE}: MemAvailable ${LAST_MIB}MiB >= ${MIN_MIB}MiB; proceeding with plan."
      PROCEED=true
      break
    fi
    echo "${NODE}: MemAvailable ${LAST_MIB}MiB < ${MIN_MIB}MiB; waiting."
  else
    echo "${NODE}: could not read MemAvailable (ssh/awk failed); waiting."
  fi
  if [ "$SECONDS" -ge "$DEADLINE" ]; then break; fi
  SLEEP_SECONDS=$((DEADLINE - SECONDS))
  if [ "$SLEEP_SECONDS" -gt "$POLL_SECONDS" ]; then SLEEP_SECONDS="$POLL_SECONDS"; fi
  if [ "$SLEEP_SECONDS" -lt 1 ]; then SLEEP_SECONDS=1; fi
  sleep "$SLEEP_SECONDS"
done
if [ "$PROCEED" != true ]; then
  echo "::warning::Skipping Ansible plan for ${NODE}: MemAvailable ${LAST_MIB}MiB stayed below ${MIN_MIB}MiB for ${WAIT_SECONDS}s."
  jq -n --arg node "$NODE" '{node: $node, playbook: "cp-memory-headroom", has_changes: false,
    stats: {($node): {ok: 0, changed: 0, skipped: 1, failures: 0, unreachable: 0}},
    changed_tasks: [], failed_tasks: []}' >"$OUT/${NODE}-cp-memory-headroom.fmt.json"
  exit 0
fi

# ---- check + diff (plan-ansible-node.yml の run_ansible と同じ判定) ----
cd ansible || exit 1
# shellcheck disable=SC1091
source .venv/bin/activate

run_ansible() {
  local playbook="$1" node="$2" playbook_name="$3" output_file="$4"
  shift 4
  local json_file="$OUT/${node}-${playbook_name}.json"
  local ansible_exit fmt_exit
  ANSIBLE_STDOUT_CALLBACK=json \
    ansible-playbook \
    -i inventories/production/hosts.yml \
    "$playbook" \
    --limit "$node" \
    -e "ansible_ssh_common_args=''" \
    -e "node_name=$node" \
    "$@" \
    --check --diff \
    >"$json_file" \
    2>"$OUT/${node}-${playbook_name}.stderr" </dev/null
  ansible_exit=$?
  if [ "$ansible_exit" -ne 0 ] && [ "$ansible_exit" -ne 2 ]; then
    echo "::error::Ansible playbook $playbook failed with exit code $ansible_exit on $node"
    cat "$OUT/${node}-${playbook_name}.stderr"
    return "$ansible_exit"
  fi
  ansible-plan-formatter --node "$node" --playbook "$playbook_name" \
    <"$json_file" >"$output_file"
  fmt_exit=$?
  # exit 0=no changes, 2=changes detected, 1=tool error
  if [ "$fmt_exit" -ne 0 ] && [ "$fmt_exit" -ne 2 ]; then
    echo "::error::ansible-plan-formatter failed for $playbook_name on $node"
    return 1
  fi
  # Ansible exit 2 は failed hosts。整形した失敗結果は残しつつ node としても失敗にする。
  return "$ansible_exit"
}

rc=0
run_ansible "playbooks/control-plane.yml" "$NODE" "control-plane" \
  "$OUT/${NODE}-control-plane.fmt.json" || rc=$?
if [ "$rc" -eq 0 ] && [ -f "playbooks/node-${NODE}.yml" ]; then
  run_ansible "playbooks/node-${NODE}.yml" "$NODE" "node-${NODE}" \
    "$OUT/${NODE}-node-specific.fmt.json" || rc=$?
fi
exit "$rc"
