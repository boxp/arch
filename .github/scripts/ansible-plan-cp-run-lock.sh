#!/usr/bin/env bash
# BOXP-855: Plan run どうしの相互排他 (run lock) を CP 上で取り、kill されるまで保持する (spec §5.1 run lock)。
#   usage: ansible-plan-cp-run-lock.sh NODE WAIT_SECONDS  (出力・終了コードは ansible-plan-cp-lock.sh と同じ)
# CP lock とは別のファイル。supervisor が shanghai-1 → 2 → 3 の順に取り run の終わりまで保持する。
# Apply/Upgrade は取らない。CP 上のモジュール実行の静止は待たない (それは CP lock の役目)。
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export CP_PLAN_REMOTE_LOCK="${CP_PLAN_RUN_REMOTE_LOCK:-/run/lock/boxp-ansible-plan-run.lock}"
export CP_PLAN_LOCK_IDLE_CHECK=0
exec "$SCRIPT_DIR/ansible-plan-cp-lock.sh" "$@"
