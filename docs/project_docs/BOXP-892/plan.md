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
- AWS はアカウント 839695154978 の tfaction ロール（apply=AdministratorAccess）で全 target group を扱っており、本人管理下がこのアカウントだけなら前提に合う。別アカウント追加時はロール追加が必要（今回はしない）。
- Longhorn の import 対象は `boxp-longhorn-drive` だけのまま。

## 境界

- 既存の請求有効状態と請求先を維持する（CD-03）。bootstrap は請求先を読むだけで止まらない。Terraform は `ignore_changes = [billing_account]` で請求先を設定・変更・解除しない（provider は未記載の billing_account を「請求先を外す」差分として扱うため）。無関係な有料資源は作らない。
- 単一プロジェクトの権限範囲は今回の Longhorn リソースに対するもので、基盤全体の設計制約ではない（CD-04）。
- 権限はこのプロジェクト内だけ（plan=viewer、apply=viewer+serviceUsageAdmin、apply は main push のみ）。
- 鍵ファイル・トークン・クライアントシークレットを Git / state / ログに置かない。
- 本番バックアップ（S3・BackupTarget default）に触れない。

## Lean / TLA+

使わない。状態機械の規則はなく、宣言的な設定と外部（Google）の応答で結果が決まるため。検証は terraform validate と CI plan / 適用後の再 plan で行う。
