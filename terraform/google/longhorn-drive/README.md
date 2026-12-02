# terraform/google/longhorn-drive

Longhorn の Google Drive バックアップ試験（BOXP-891）で使う Google Cloud プロジェクト
`boxp-longhorn-drive` を Terraform で管理する（BOXP-892）。本番バックアップ（S3）とは無関係。

## Terraform で管理するもの

| 対象 | 方法 |
| --- | --- |
| プロジェクト `boxp-longhorn-drive` | 本人が作成済み。`import` で取り込む（新規作成しない）。`prevent_destroy` |
| API の有効化（Drive・WIF 用・読取用） | `google_project_service`（課金が発生する資源は作らない） |
| 請求先 | 管理しない。既存の請求有効状態と請求先をそのまま維持する（`ignore_changes = [billing_account]`。書かずに管理すると provider が請求先を外す差分を出すため） |

state は他の作業ディレクトリと同じ S3（`tfaction-state`）。秘密は入らない（プロジェクトと API の状態だけ）。

## CI の認証

共通基盤（[`../README.md`](../README.md)、[`../bootstrap.sh`](../bootstrap.sh)）を使う。基盤プロジェクトは用途中立な `boxp-terraform-ci`（TD-04 で移行。移行前は旧ペアがこのプロジェクトにある）。
共通ペアの権限は BOXP-902 で全プロジェクト共通の plan=`roles/viewer`、apply=`roles/owner` になった（旧: apply=`roles/viewer` と `roles/serviceusage.serviceUsageAdmin`）。このディレクトリで管理する範囲（import と API 有効化のみ）は変わらない。

`bootstrap.sh` の出力（プロジェクト番号 19284973664・Provider `github-actions/boxp-arch`・SA `tfaction-plan` / `tfaction-apply`）を受け、
`tfaction-root.yaml` に `terraform/google/**` の target group を足し、この作業ディレクトリに `tfaction.yaml` を置いた。
CI の plan で import と API 有効化だけ（削除・再作成・name の差分なし、billing_account は ignore_changes で差分に出ない）を確かめてから merge した（#15963）。

## 反映結果（2026-12-01）

- plan（#15963、run 46692777362）: `1 to import, 7 to add, 0 to change, 0 to destroy`。請求先・name は既存のまま。
- apply（main push、run 46693861916）: `Apply complete! Resources: 1 imported, 7 added, 0 changed, 0 destroyed.`
- import 完了後に `import` ブロックを外し、再 plan で差分なしを確かめる。

## コード化しないもの（公式に API / Terraform で作れない）

Longhorn の rclone が使う「通常のユーザー同意」用の設定は、Google Auth Platform のコンソールでしか作れない。

| 設定 | 根拠 |
| --- | --- |
| ブランディング・対象（外部・本番）・データアクセス（`drive.file`） | Terraform の `google_iap_brand` / `google_iap_client` は IAP OAuth Admin API を使うが、同 API は 2025-01-22 に非推奨、2026-03-19 に停止。移行ガイドは「Google Cloud コンソールで作成・管理する」としか示していない（<https://docs.cloud.google.com/iap/docs/deprecations/migrate-oauth-client>）。また IAP 用で、Drive の同意画面の代わりにはならない |
| OAuth クライアント（種類: デスクトップ アプリ） | 作成手順はコンソールの「クライアント」→「クライアントを作成」だけ。シークレットはハッシュ化され、作成時に一度だけ表示・ダウンロードできる（<https://support.google.com/cloud/answer/15549257>）。仮に API があっても、Terraform に置けばシークレットが state に入る |
| `gcloud iam oauth-clients` / `google_iam_oauth_client` | Workforce Identity Federation（組織の従業員 ID 連携）用で、別用途。個人アカウントの Drive 同意には使えない |

クライアント種別と同意ページの整合:

- 同意ページ（BOXP-869 方式）は rclone と同じループバック `http://127.0.0.1:53682/` を戻り先にし、PKCE を付け、
  開けない画面の URL を本人が貼る。Google はデスクトップ アプリにループバック IP の戻り先を推奨し、
  デスクトップ アプリは戻り先 URI の登録が要らない。手動コピーの OOB 方式は廃止済みなので使わない
  （<https://developers.google.com/identity/protocols/oauth2/native-app>）。→ 種類は **デスクトップ アプリ**。
  ウェブ アプリにすると戻り先 URI の登録が要り、同意ページの方式と合わない。
- 公開ステータスがテストのままだと同意が 7 日で切れる。本番（「アプリを公開」）にする
  （<https://support.google.com/cloud/answer/15549945>）。`drive.file` は機密でないスコープなので審査は不要。
- 6 か月使われない OAuth クライアントは自動で削除される（同上 15549257）。長く使わないなら作り直す前提。

本人が一度だけ行う操作（シークレットはチャット・票・Git に貼らない）:

1. Google Auth Platform →「ブランディング」: アプリ名とサポートメール。
2. 「対象」: 外部 →「アプリを公開」で本番。
3. 「データアクセス」: `https://www.googleapis.com/auth/drive.file` だけ。
4. 「クライアント」→ 作成 → **デスクトップ アプリ**。ID とシークレットは同意ページ（Cloudflare Access で本人だけ）にだけ入れる。

## CI の実行用アカウントの切替（TD-04、2026-12-01）

本人が `boxp-terraform-ci`（プロジェクト番号 894902024592）で `bootstrap.sh` を完了し、新しい共通ペア
`tfaction-plan@boxp-terraform-ci.iam.gserviceaccount.com` / `tfaction-apply@boxp-terraform-ci.iam.gserviceaccount.com`
（Provider `projects/894902024592/locations/global/workloadIdentityPools/github-actions/providers/boxp-arch`）を作った。
`tfaction-root.yaml` の `terraform/google/**` をこのペアに切り替え、新 plan SA の CI plan で No changes、merge 後の新 apply SA の apply で 0 changed を確かめる。
旧ペア（`boxp-longhorn-drive` 内）は確認が済むまで残す。
- BOXP-902（2026-12-02）: 共通ペアを plan=`roles/viewer`・apply=`roles/owner` に変えた後、この README だけを変える PR で
  基盤（`boxp-terraform-ci`）と別のこのプロジェクトに対して、CI の plan と main push の apply が差分なしで通ることを確かめる。
