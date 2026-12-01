# terraform/google/longhorn-drive

Longhorn の Google Drive バックアップ試験（BOXP-891）で使う Google Cloud プロジェクト
`boxp-longhorn-drive` を Terraform で管理する（BOXP-892）。本番バックアップ（S3）とは無関係。

## Terraform で管理するもの

| 対象 | 方法 |
| --- | --- |
| プロジェクト `boxp-longhorn-drive` | 本人が作成済み。`import` で取り込む（新規作成しない）。`prevent_destroy` |
| API の有効化（Drive・WIF 用・読取用） | `google_project_service`（請求先なしで使えるものだけ） |

state は他の作業ディレクトリと同じ S3（`tfaction-state`）。秘密は入らない（プロジェクトと API の状態だけ）。

## CI の認証（一度きりの準備）

GitHub Actions は Workload Identity Federation の短期資格情報だけで Google Cloud に入る（鍵ファイルなし）。
その土台（Pool / Provider / サービスアカウント 2 つ）は、Terraform 自身が使う認証なので
本人が一度だけ [`bootstrap.sh`](./bootstrap.sh) を Google Cloud Shell で実行して作る。

- plan 用 `tfaction-plan`: このプロジェクトの `roles/viewer` だけ。boxp/arch のワークフローから借用可。
- apply 用 `tfaction-apply`: このプロジェクトの `roles/viewer` と `roles/serviceusage.serviceUsageAdmin` だけ。
  main への push（`event_name:ref` が `push:refs/heads/main`）からだけ借用可。subject だけだと main 上の
  workflow_dispatch / schedule も通るため、event_name も見る。
- Provider は boxp/arch の不変 ID（repository_id / repository_owner_id）以外のトークンを受け付けない。
- 請求先が紐づいていたら止まる（課金を追加しない）。

実行後に出る 4 行（プロジェクト番号・Provider 名・サービスアカウントのメール、秘密ではない）を受け取ったら、
同じ PR で `tfaction-root.yaml` に `terraform/google/**` の target group を足し、この作業ディレクトリに `tfaction.yaml` を置く。
CI の plan で import と API 有効化だけ（削除・再作成・billing_account / name の差分なし）を確かめるまで merge しない。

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
