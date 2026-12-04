#!/usr/bin/env bash
# BOXP-920: ansible-plan-cp-conflicts.sh の試験 (worker-hwe-kernel-spec §3 の例外と例)。偽の gh で GitHub API を模す。
#   - 既定ブランチに未登録の workflow (run 一覧が 404) は競合なしとして飛ばす
#   - workflow 一覧そのもの・登録済み workflow の run 一覧が読めなければ非0 (欠測)
#   - 登録済み workflow の未完了 run は 1 行ずつ出す
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TARGET="${CP_CONFLICTS_TEST_TARGET:-$SCRIPT_DIR/ansible-plan-cp-conflicts.sh}"
PASS=0
FAIL=0
check() { # check NAME EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then
    PASS=$((PASS + 1))
    echo "ok   $1"
  else
    FAIL=$((FAIL + 1))
    echo "FAIL $1: expected [$2] got [$3]"
  fi
}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
# 偽の gh: `gh api PATH [--jq EXPR]`。FIX/<PATH を _ に置換> があればそれを返し、
# FIX/<...>.fail があれば 404/502 相当で非0、どちらも無ければ 404 で非0。
cat >"$tmp/bin/gh" <<'GH'
#!/usr/bin/env bash
[ "$1" = api ] || exit 2
path="$2"; shift 2
expr=.
while [ $# -gt 0 ]; do case "$1" in --jq) expr="$2"; shift 2 ;; *) shift ;; esac; done
key=$(printf '%s' "${path%%\?*}" | tr '/' '_')
if [ -f "$FIX/$key.fail" ] || [ ! -f "$FIX/$key" ]; then echo "gh: Not Found (HTTP 404)" >&2; exit 1; fi
jq -r "$expr" "$FIX/$key"
GH
chmod +x "$tmp/bin/gh"
R=repos_o_r_actions
setup() { # setup NAME 登録済みworkflowのファイル名...
  FIX="$tmp/$1"
  mkdir -p "$FIX"
  shift
  local paths="" wf
  for wf in "$@"; do paths="$paths{\"path\":\".github/workflows/$wf\"},"; done
  echo "{\"total_count\":$#,\"workflows\":[${paths%,}]}" >"$FIX/${R}_workflows"
  for wf in "$@"; do echo '{"workflow_runs":[]}' >"$FIX/${R}_workflows_${wf}_runs"; done
}
run() {
  PATH="$tmp/bin:$PATH" FIX="$FIX" GITHUB_REPOSITORY=o/r GITHUB_RUN_ID=9 "$TARGET" 2>/dev/null
  echo "rc=$?"
}

# 1. merge 前: worker-hwe-kernel.yml は未登録 → 問い合わせず競合なし
setup unregistered apply-ansible.yml upgrade-k8s.yml plan-ansible.yml
check "unregistered workflow is skipped" "rc=0" "$(run)"

# 2. 登録済みで未完了 run あり → 1 行出る
setup running apply-ansible.yml upgrade-k8s.yml worker-hwe-kernel.yml plan-ansible.yml
echo '{"workflow_runs":[{"id":42,"status":"in_progress"},{"id":41,"status":"completed"}]}' \
  >"$FIX/${R}_workflows_worker-hwe-kernel.yml_runs"
check "registered running workflow is reported" "worker-hwe-kernel-running:42
rc=0" "$(run)"

# 3. 登録済みなのに run 一覧が読めない → 非0
setup runs-unreadable apply-ansible.yml upgrade-k8s.yml worker-hwe-kernel.yml plan-ansible.yml
touch "$FIX/${R}_workflows_upgrade-k8s.yml_runs.fail"
check "registered workflow runs unreadable -> nonzero" "rc=1" "$(run)"

# 4. workflow 一覧が読めない → 非0
setup list-unreadable apply-ansible.yml upgrade-k8s.yml plan-ansible.yml
touch "$FIX/${R}_workflows.fail"
check "workflow list unreadable -> nonzero" "rc=1" "$(run)"

echo
echo "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
