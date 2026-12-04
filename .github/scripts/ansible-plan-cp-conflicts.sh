#!/usr/bin/env bash
# BOXP-855: CP の並列 Plan と競合する run を1行ずつ出す (spec §5.1)。何も出なければ競合なし。
#   - Apply Ansible / Upgrade Kubernetes / Worker HWE Kernel (lolice-production-cluster-mutation) の未完了 run
#   - CP を1台ずつ別 job にした旧形式の Plan run の、未完了の `Plan shanghai-N` job (lock を取らない)
# GitHub API が読めなければ非0で終わる (supervisor は2回続けば欠測として degrade する)。
set -euo pipefail
repo="${GITHUB_REPOSITORY:?}"
self="${GITHUB_RUN_ID:-0}"

# 既定ブランチに未登録の workflow (merge 前など) は run を持てず、run 一覧 API が 404 になるので飛ばす
# (worker-hwe-kernel-spec §3 の例外)。登録の有無は workflow 一覧で判定し、一覧が読めなければ非0。
registered=$(gh api "repos/$repo/actions/workflows?per_page=100" --jq '.workflows[].path')
for wf in apply-ansible.yml upgrade-k8s.yml worker-hwe-kernel.yml; do
  grep -qxF ".github/workflows/$wf" <<<"$registered" || continue
  ids=$(gh api "repos/$repo/actions/workflows/$wf/runs?per_page=100" \
    --jq '.workflow_runs[] | select(.status != "completed") | .id')
  for id in $ids; do echo "${wf%.yml}-running:$id"; done
done

ids=$(gh api "repos/$repo/actions/workflows/plan-ansible.yml/runs?per_page=100" \
  --jq ".workflow_runs[] | select(.status != \"completed\" and .id != $self) | .id")
for id in $ids; do
  legacy=$(gh api "repos/$repo/actions/runs/$id/jobs?per_page=50" \
    --jq '[.jobs[] | select(.status != "completed" and (.name | test("^Plan shanghai-")))] | length')
  if [ "$legacy" -gt 0 ]; then echo "legacy-plan-running:$id"; fi
done
