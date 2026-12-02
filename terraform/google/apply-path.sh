# shellcheck shell=bash
# 読み込む側（bootstrap.sh / grant-project.sh）が使う定数だけを置く。
# shellcheck disable=SC2034
# BOXP-902: bootstrap.sh と grant-project.sh が共有する「apply 用 SA を借りられる唯一の経路」の定義。
# bootstrap.sh はこの式で OIDC Provider を作り・更新し、grant-project.sh は owner を付ける前に
# Provider の実際の値がこの式と完全に一致することを確かめる（部分一致では通さない）。
#
# - workflow_ref は実行を起動した最上位ワークフローのファイルと ref（GitHub の OIDC トークンに常に入る）。
#   apply.yaml の apply ジョブは再利用可能ワークフローではない通常のジョブなので、
#   再利用可能ワークフロー向けの job_workflow_ref ではなく workflow_ref で照合する。
# - main への push で動いた apply.yaml だけが "trusted"。main の workflow_dispatch / schedule、
#   main push で動く他のワークフロー（apply-ansible.yml など）、PR・他ブランチは "untrusted"。
#   PR の plan では event_name が push でないため、&& の短絡で後ろの比較は評価されない。
# - 名前（boxp/arch）を含むが、Provider の attribute condition で不変 ID も照合しているので、
#   改名後の別リポジトリは通らない（改名すると apply が止まる側に倒れる）。

# boxp/arch と boxp の不変 ID（名前の付け替えで別リポジトリが同名になっても通さない）
GITHUB_REPOSITORY_ID="755165769"
GITHUB_REPOSITORY_OWNER_ID="1819576"
POOL_ID="github-actions"
PROVIDER_ID="boxp-arch"
APPLY_WORKFLOW_REF="boxp/arch/.github/workflows/apply.yaml@refs/heads/main"
APPLY_ATTRIBUTE="tf_apply"
APPLY_ATTRIBUTE_VALUE="trusted"
TF_APPLY_EXPR="(assertion.event_name == 'push' && assertion.ref == 'refs/heads/main' && assertion.workflow_ref == '${APPLY_WORKFLOW_REF}') ? '${APPLY_ATTRIBUTE_VALUE}' : 'untrusted'"
PROVIDER_ATTRIBUTE_CONDITION="assertion.repository_id=='${GITHUB_REPOSITORY_ID}' && assertion.repository_owner_id=='${GITHUB_REPOSITORY_OWNER_ID}'"
