#!/usr/bin/env bash
# BOXP-855: Apply Ansible / Upgrade Kubernetes の job が、ノードを変更する前に CP 3台の Plan lock を取る
# (Owner 選択 A。仕様: Obsidian Projects/arch-ansible-plan/spec.md §5.1)。
#   usage: cp-mutation-lock.sh acquire|check|release
#   acquire: shanghai-1 → 2 → 3 の決まった順に lock を取る (ansible-plan-cp-lock.sh。取った後 CP 上の
#            モジュール実行が無くなるのを待つ)。保持プロセスは背景に残り、release か job 終了まで続く。
#            待ちの合計が CP_MUTATION_LOCK_WAIT_SECONDS を超えた・lock 取得が異常終了した -> 取った lock を外して 1。
#            SSH 不達は CP_MUTATION_LOCK_UNREACHABLE_ATTEMPTS 回試し、だめなら取った lock を外して 1 (fail-closed。
#            runner から届かなくても別 runner の Plan からは届いて lock を持っているかもしれないため)。
#   check:   acquire が3台とも取り終えていて、すべて保持されたままなら 0。そうでなければ 1 (変更 step の前に止める)。
#            変更 step の開始後は確かめない: 適用中に lock を失っても Apply は止めない (部分適用を避ける)。
#            その間に Plan が lock を取っても、Plan 側は取得直後に Apply/Upgrade の run を確かめて外し、
#            GitHub API が読めなければ始めない (fail-closed、spec §5.1/§5.5) ので CP 上で重ならない。
#   release: 保持を終える。失っていた lock は警告だけ残す。常に 0。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ansible-plan-cp-common.sh disable=SC1091
source "$SCRIPT_DIR/ansible-plan-cp-common.sh"

read -r -a NODES <<<"${CP_MUTATION_LOCK_NODES:-shanghai-1 shanghai-2 shanghai-3}"
STATE="${CP_MUTATION_LOCK_STATE_DIR:-${RUNNER_TEMP:-/tmp}/cp-mutation-lock}"
LOCK_CMD="${CP_MUTATION_LOCK_CMD:-$SCRIPT_DIR/ansible-plan-cp-lock.sh}"
WAIT_S="${CP_MUTATION_LOCK_WAIT_SECONDS:-2700}"
POLL_S="${CP_MUTATION_LOCK_POLL_SECONDS:-1}"
ATTEMPTS="${CP_MUTATION_LOCK_UNREACHABLE_ATTEMPTS:-3}"
RETRY_SLEEP_S="${CP_MUTATION_LOCK_RETRY_SLEEP_SECONDS:-10}"
SSH_CONFIG="${CP_MUTATION_LOCK_SSH_CONFIG:-$HOME/.ssh/config}"

now_ms() {
  local t
  t=$(date +%s%N)
  echo $((t / 1000000))
}
to_ms() { awk -v s="$1" 'BEGIN{printf "%d", s * 1000}'; }
log() { echo "[cp-mutation-lock] $*" >&2; }

# job の SSH config は対象ノードしか持たないので、他の CP にも bastion 経由で届くようにする
ensure_ssh_hosts() {
  local n ip
  [ -f "$SSH_CONFIG" ] || return 0
  for n in "${NODES[@]}"; do
    ip=$(cp_plan_node_ip "$n") || continue
    grep -qx "Host $ip" "$SSH_CONFIG" && continue
    printf '\nHost %s\n  HostName %s\n  User boxp\n  IdentityFile ~/.ssh/id_ed25519\n  ProxyJump bastion\n  StrictHostKeyChecking accept-new\n' \
      "$ip" "$ip" >>"$SSH_CONFIG"
  done
}

release_all() {
  local n pid
  rm -f "$STATE/complete"
  for n in "${NODES[@]}"; do
    [ -f "$STATE/$n.pid" ] || continue
    pid=$(cat "$STATE/$n.pid")
    if [ -f "$STATE/$n.acquired" ] && ! kill -0 "$pid" 2>/dev/null; then
      echo "::warning::control plane lock on $n was lost before release (another Plan could have started there)"
    fi
    kill -TERM -- "-$pid" 2>/dev/null || true
    rm -f "$STATE/$n.pid" "$STATE/$n.acquired"
  done
}

acquire() {
  local n attempt pid deadline_ms remaining_ms out
  rm -rf "$STATE"
  mkdir -p "$STATE"
  ensure_ssh_hosts
  deadline_ms=$(($(now_ms) + $(to_ms "$WAIT_S")))
  for n in "${NODES[@]}"; do
    attempt=0
    while :; do
      attempt=$((attempt + 1))
      remaining_ms=$((deadline_ms - $(now_ms)))
      if [ "$remaining_ms" -le 0 ]; then
        echo "::error::could not take the control plane Plan lock on $n within ${WAIT_S}s; nothing was applied (re-run after the running Plans finish)"
        release_all
        return 1
      fi
      out="$STATE/$n.out"
      : >"$out"
      # 別セッションにして、job の他のプロセスへのシグナルに巻き込まれないようにする。
      # GitHub Actions は背景プロセスを step の終わりでは止めず、job の終わり (Cleaning up orphan processes) で止める
      # (upgrade-k8s.yml の readyz watch が同じ前提で step をまたいで動いている。例: run 44634914816)。
      # 万一 step の終わりで止まっても、変更 step 直前の check が失敗し何も適用しない (安全側)。
      setsid "$LOCK_CMD" "$n" "$(((remaining_ms + 999) / 1000))" >"$out" 2>"$STATE/$n.err" </dev/null &
      pid=$!
      echo "$pid" >"$STATE/$n.pid"
      log "waiting for $n (attempt $attempt)"
      while :; do
        if grep -q '^ACQUIRED' "$out" 2>/dev/null; then
          touch "$STATE/$n.acquired"
          log "acquired $n"
          break 2
        fi
        if ! kill -0 "$pid" 2>/dev/null; then
          rm -f "$STATE/$n.pid"
          if grep -q '^UNREACHABLE' "$out" 2>/dev/null; then
            if [ "$attempt" -ge "$ATTEMPTS" ]; then
              echo "::error::$n is unreachable over SSH after $attempt attempts; cannot take its control plane Plan lock, so nothing was applied (a Plan on another runner may still reach it; re-run once it is reachable)"
              release_all
              return 1
            fi
            sleep "$RETRY_SLEEP_S"
            continue 2
          fi
          echo "::error::taking the control plane Plan lock on $n failed ($(tr '\n' ' ' <"$STATE/$n.err" | cut -c1-200)); nothing was applied"
          release_all
          return 1
        fi
        if [ "$(now_ms)" -ge "$deadline_ms" ]; then
          echo "::error::could not take the control plane Plan lock on $n within ${WAIT_S}s; nothing was applied (re-run after the running Plans finish)"
          release_all
          return 1
        fi
        sleep "$POLL_S"
      done
    done
  done
  touch "$STATE/complete"
  log "holding: $(find "$STATE" -maxdepth 1 -name '*.acquired' -printf '%f\n' | sed 's/\.acquired$//' | sort | paste -sd, -)"
  return 0
}

check_held() {
  local n lost=""
  if [ ! -f "$STATE/complete" ]; then
    echo "::error::control plane Plan locks were not taken (acquire did not finish); nothing was applied (re-run)"
    return 1
  fi
  for n in "${NODES[@]}"; do
    [ -f "$STATE/$n.acquired" ] || continue
    kill -0 "$(cat "$STATE/$n.pid" 2>/dev/null || echo 0)" 2>/dev/null || lost="${lost:+$lost,}$n"
  done
  if [ -n "$lost" ]; then
    echo "::error::control plane Plan lock was lost on $lost before applying; nothing was applied (re-run)"
    return 1
  fi
  return 0
}

case "${1:-}" in
  acquire) acquire ;;
  check) check_held ;;
  release)
    [ -d "$STATE" ] && release_all
    exit 0
    ;;
  *)
    echo "usage: $0 acquire|check|release" >&2
    exit 2
    ;;
esac
