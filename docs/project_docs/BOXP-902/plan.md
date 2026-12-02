# BOXP-902: GCP 全プロジェクトに Terraform 共通 apply の Owner・plan の Viewer を付与

## 目的

BOXP-892 で作った鍵なしの共通ペア（`boxp-terraform-ci` の `tfaction-plan` / `tfaction-apply`）に、本人管理下の全 GCP プロジェクト（`boxp-longhorn-drive`・基盤を含む、将来分も）で plan=`roles/viewer`、apply=`roles/owner` を付ける。旧案（apply=editor、Longhorn・基盤の除外）は本人指示で上書き。AWS・旧ペア撤去は対象外。

## 付与前の確認（apply が信頼済み main の経路に限られているか）

- main は ruleset で PR 必須・`status-check` 必須（承認数 0、admin のみバイパス）。
- BOXP-892 の apply 借用条件は `attribute.event_ref == push:refs/heads/main` だけ。main への push で `id-token: write` を持つワークフローは `apply.yaml` と `apply-ansible.yml` の 2 つで、後者（とその中の第三者 action）も apply SA を借りられる状態だった。
- → owner を付ける前に、借用条件を `event_name == 'push' && ref == 'refs/heads/main' && workflow_ref == 'boxp/arch/.github/workflows/apply.yaml@refs/heads/main'` に絞る（属性マッピングの三項演算子で `attribute.tf_apply = trusted`。三項演算子は GCP の公式例あり）。旧条件は外す。

## 変更

1. `terraform/google/bootstrap.sh`: Provider に `attribute.tf_apply` を追加、apply SA の借用を `attribute.tf_apply/trusted` に切替、旧 `event_ref` 条件を削除。プロジェクトへの付与（Longhorn 試験範囲）は grant-project.sh へ移す。
2. `terraform/google/grant-project.sh`: 方針固定（plan=viewer / apply=owner、役割引数は拒否）。`--all` は Longhorn・基盤も含む。owner 付与前に「Provider の式」「apply SA の許可が trusted 1 つだけ」「ユーザー管理の鍵なし」を読み取りで確認し、満たさなければ何も付けない。付与後に実効 IAM を読み戻して表で出す。拒否時は別の役割で代用せず失敗で終える。`--check` は読み戻しだけ。
3. `tests/terraform-google/grant-project-test.sh` と `.github/workflows/test-terraform-google-scripts.yml`: gcloud スタブで上の規則を確認（旧スクリプトで失敗することを確認済み）。
4. README を新方針に更新。

## 本人の一度きり操作（agent は GCP の資格情報を持たない）

Cloud Shell で `bootstrap.sh` → `grant-project.sh --all` を 1 回。読み戻しの表を返す。

## 確認（後続）

- 本人の読み戻し表（全プロジェクト OK）。
- 実 CI: `terraform/google/` に読み戻し用の target（全プロジェクトの IAM を data で読み、plan SA=viewer / apply SA=owner を precondition で確かめる、リソースなし）を追加し、PR の plan（plan SA）と main push の apply（apply SA・新しい借用条件）で、Longhorn・基盤以外のプロジェクトを含めて無変更を確認する。

## 仕様駆動の適用判断

IAM 付与と WIF 条件の設定（設定・運用スクリプト）で、状態機械として述べる規則はないため Lean / TLA+ は使わない。規則（付与する役割・前提確認・代用しない）はチケットから期待値を書いたスタブテストで確認する。

## レビュー対応（codex review P1 ×3）

- 借用条件は `job_workflow_ref`（再利用可能ワークフロー向け）ではなく `workflow_ref`（最上位ワークフロー）で照合する。apply.yaml の apply ジョブは通常のジョブのため。
- 式は `terraform/google/apply-path.sh` に置き、bootstrap.sh と grant-project.sh が共有する。grant-project.sh は Provider の `attribute.tf_apply` と attribute condition を期待値と完全一致で比べる（部分一致では `|| true` 付きの式も通るため）。
- ユーザー管理鍵の一覧取得に失敗したら「鍵なし」とみなさず止まる。
- Lean / TLA+ は使わない（IAM 設定と運用スクリプトで、状態遷移の規則がない。挙動は gcloud スタブのテストで確認）。
