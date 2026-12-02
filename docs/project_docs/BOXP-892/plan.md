# BOXP-892: boxp/arch の Terraform で Longhorn 用 Google Cloud 設定を管理する

## 目的

BOXP-891（Longhorn の Google Drive バックアップ試験）の Google Cloud 設定を、毎回コンソールで作らず arch の Terraform（tfaction）で再現できるようにする。

## 調査結果

- arch に Google の作業ディレクトリ・CI 認証はなかった（tfaction-root.yaml の available_providers に google はあるが target group なし。CI は AWS OIDC のみ）。
- 公式に Terraform で扱えるもの: プロジェクト（`google_project`、import）、API 有効化（`google_project_service`）、WIF。
- 扱えないもの: Google Auth Platform の同意画面（ブランディング・対象・データアクセス）と通常の OAuth クライアント。IAP OAuth Admin API（`google_iap_brand` / `google_iap_client`）は 2026-03-19 停止済みで、かつ IAP 用。根拠は `terraform/google/longhorn-drive/README.md`。

## 方針

1. この PR（#15963）: `terraform/google/longhorn-drive`（本人作成済みプロジェクト `boxp-longhorn-drive` を import、API 有効化）、WIF の一度きりの準備スクリプト `bootstrap.sh`、plan / apply ワークフローへの Google 認証ステップ（target が Google のときだけ動く）。
2. 本人: Cloud Shell で `terraform/google/bootstrap.sh` を 1 回実行し、出力 4 行（秘密ではない）を返す。Google Auth Platform で同意画面とデスクトップ アプリのクライアントを作る（API がないため）。
3. 同じ PR に `tfaction-root.yaml` の `terraform/google/**` target group（WIF provider / SA）と作業ディレクトリの `tfaction.yaml` を足す（プロジェクト番号が要るため 2. の出力待ち）。CI の plan で import のみ・削除や再作成なし・billing_account/name の差分なしを確認するまで **この PR は merge しない**。確認後に merge → apply → 再 plan で差分なしを読み戻す。

## 共通基盤化（TD-03, CD-04）

- `terraform/google/bootstrap.sh` を共通基盤（WIF Pool/Provider と SA 2 つ、基盤プロジェクト既定 `boxp-longhorn-drive`）に移し、各プロジェクトへの権限は `terraform/google/grant-project.sh` でプロジェクトごとに付ける。target group は `terraform/google/**` 1 つで全プロジェクトを扱う。
- 組織なしの個人アカウントではプロジェクトより上に継承点がなく、SA は組織外でプロジェクトを作れない（公式）。そのため将来のプロジェクトは本人が作成し、1 回 `grant-project.sh` を実行する。
- Longhorn の import 対象は `boxp-longhorn-drive` だけのまま。

## 境界

- 既存の請求有効状態と請求先を維持する（CD-03）。bootstrap は請求先を読むだけで止まらない。Terraform は `ignore_changes = [billing_account]` で請求先を設定・変更・解除しない（provider は未記載の billing_account を「請求先を外す」差分として扱うため）。無関係な有料資源は作らない。
- 単一プロジェクトの権限範囲は今回の Longhorn リソースに対するもので、基盤全体の設計制約ではない（CD-04）。
- 権限はこのプロジェクト内だけ（plan=viewer、apply=viewer+serviceUsageAdmin、apply は main push のみ）。
- 鍵ファイル・トークン・クライアントシークレットを Git / state / ログに置かない。
- 本番バックアップ（S3・BackupTarget default）に触れない。

## Lean / TLA+

使わない。状態機械の規則はなく、宣言的な設定と外部（Google）の応答で結果が決まるため。検証は terraform validate と CI plan / 適用後の再 plan で行う。

## 2026-12-01 追記: plan の認証ステップを先行 PR に分割

- `terraform/google/**` の target group を足した後の CI plan（run 46688212243）は `could not find default credentials` で失敗した。
  plan は `pull_request_target` で **main 側の** `wc-plan.yaml` を使うため、この PR で足した `google-github-actions/auth` が効かない。
- 認証ステップ（`wc-plan.yaml` / `apply.yaml` / `actions.lock` / `.gitignore`）だけを先行 PR #15965 に分け、先に main に入れる。
  `gcp_service_account` のない既存 target ではスキップされ、Terraform 対象を含まないので apply も走らない。
- #15965 の merge 後、この PR の plan を再実行し、import と API 有効化だけ・billing/name 差分なしを確かめる（CD-02 のとおりそれまで merge しない）。
- TD-03: CI の実行主体は共通の 1 ペア（`tfaction-plan` / `tfaction-apply`）のまま。既存プロジェクトは `grant-project.sh --all` で 1 回、将来分は作成時に 1 回。`boxp-longhorn-drive` は CD-01 の範囲のため除外。

## 2026-12-01 追記: 共通ペアを用途中立な基盤プロジェクトへ移す（TD-04）

- 問題: 共通の plan / apply SA が `boxp-longhorn-drive` にあり、メールに Longhorn 固有の名前が入る。表示名では変わらない。
- 方針: 用途中立な基盤プロジェクト（既定 `boxp-terraform-ci`、請求先なし、Terraform 管理リソースは置かない）に WIF と plan / apply 各 1 つを作る `bootstrap.sh` に改める。新ペアには `boxp-longhorn-drive` で CD-01 と同じ範囲（plan=viewer、apply=viewer+serviceUsageAdmin）だけを付ける。
- 本人操作（不可避）: 組織なしではサービスアカウントがプロジェクトを作れず、作業担当に GCP 権限もないため、本人が Cloud Shell で `bootstrap.sh` を 1 回実行し 4 行を返す。
- 切替: 4 行を受けて `tfaction-root.yaml` を新ペアへ切り替える PR → CI plan（新 plan SA）で No changes → merge 後 apply（新 apply SA）で 0 changed。旧ペア・既存 state はこの確認まで残す。旧ペアの削除は確認後に本人が行う。
- `grant-project.sh --all` は新ペアで、切替確認の後に実行する（基盤プロジェクトと `boxp-longhorn-drive` は除外）。旧ペアへの `--all` 案内は取り下げる。
- Lean / TLA+: 使わない（gcloud 呼び出しの手順で、規則として述べる状態機械がない）。gcloud スタブで作成・権限付与先・再実行時の冪等・`longhorn` 名の拒否・`--all` の除外を確かめた。

## 2026-12-01 追記: 基盤作成直後の IAM_PERMISSION_DENIED（TD-05）

- 事象: 本人の Cloud Shell 実行で `boxp-terraform-ci`（894902024592）の作成と API 有効化は成功し、直後の Workload Identity Pool 作成が `IAM_PERMISSION_DENIED`（iam.workloadIdentityPools.create）。
- 判断: プロジェクト作成者には owner が付くが、作成直後や iam API 有効化直後は反映に数分かかる。旧版は 1 回の拒否で止まっていた。
- 修正: IAM 系の作成・付与（Pool / Provider / SA / 借用許可）を `run_iam` で包み、権限拒否のときだけ実行中のアカウントの基盤プロジェクトでの役割を読んで切り分ける。owner / iam.workloadIdentityPoolAdmin あり（または IAM ポリシーをまだ読めない）→ 反映待ちとして 30 秒間隔・最大 600 秒再試行。どちらも無い → 実際の権限不足として診断（アカウントと役割）を出して止める。権限拒否以外のエラーは即停止。権限の追加・プロジェクトの再作成・旧ペアや Longhorn の認証切替はしない。
- 再開: 同じコマンドの再実行で既存プロジェクトを再利用（`projects create` は呼ばれない）。
- 確認: gcloud スタブで (1) owner で 2 回拒否→3 回目成功・rc=0・4 行出力 (2) viewer のみ→1 回で「実際の権限不足」停止 (3) 上限超過→再実行案内で停止 (4) IAM ポリシー読めず→待って成功。いずれも `projects create` 0 回、本人アカウントへの権限付与 0 回。
- Lean / TLA+: 使わない（外部の応答で決まる再試行で、述べるべき状態機械の規則がない）。
