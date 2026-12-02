# terraform/google/personal-mode-app

Longhorn の Google Drive バックアップ試験（BOXP-891）で使う OAuth クライアントを置く Google Cloud プロジェクト
`personal-mode-app` を Terraform で管理する（BOXP-891 TD-01）。本番バックアップ（S3）・Drive Broker とは無関係。

本人がバックアップ先 Drive のアカウントで Personal mode として作った（2026-12-02 本人承認）。
旧方針の `boxp-longhorn-drive`（[`../longhorn-drive`](../longhorn-drive)）を「外部＋本番」にする手順は採らず、
そちらのプロジェクト・state は変更しない。

## Terraform で管理するもの

| 対象 | 方法 |
| --- | --- |
| プロジェクト `personal-mode-app` | 本人が作成済み。`import` で取り込む（新規作成・削除しない。`prevent_destroy`） |
| API の有効化 | `drive.googleapis.com` だけ（課金が発生する資源は作らない） |
| 請求先 | 管理しない（`ignore_changes = [billing_account]`）。追加課金なし |

state は他と同じ S3（`tfaction-state`）。秘密は入らない（プロジェクトと API の状態だけ）。
OAuth クライアントの ID・シークレットはここにも state にも置かない。

## 実体の照合（import 時）

- 本人申告のプロジェクト番号の候補は `706050550888`（クライアント ID の先頭の数字から）。
- CI plan の import 結果（`number`）と `project_number` 出力で照合する。一致しない・`name` に差分・削除や再作成が出たら apply しない。

## CI の認証

共通基盤（[`../README.md`](../README.md)）の `tfaction-plan` / `tfaction-apply`（`boxp-terraform-ci`）を使う。
組織がないため、このプロジェクトに 1 回だけ権限を付ける（本人、Google Cloud Shell。秘密は出ない）:

```sh
git clone --depth 1 https://github.com/boxp/arch.git
bash arch/terraform/google/grant-project.sh personal-mode-app roles/serviceusage.serviceUsageAdmin
```

- plan 用 SA には `roles/viewer` だけ、apply 用 SA には `roles/viewer` と `roles/serviceusage.serviceUsageAdmin`（API 有効化）だけ。
  `roles/editor` / `roles/owner` は付けない（このプロジェクトでは API 有効化以外を Terraform で作らない）。
- Personal mode の制約で付与が拒否された場合は、表示されたエラー文（秘密は含まれない）をそのまま作業担当に返す。権限は足さない。

## コード化しないもの

同意画面とデスクトップ アプリの OAuth クライアントはコンソールでしか作れない（根拠は [`../longhorn-drive/README.md`](../longhorn-drive/README.md)「コード化しないもの」）。
このプロジェクトでの本人の確認点（ID・シークレットはチャット・票・Git に貼らない。同意ページにだけ入れる）:

1. 「データアクセス」のスコープが `https://www.googleapis.com/auth/drive.file` だけであること。
2. 「クライアント」の種類が **デスクトップ アプリ**であること（同意ページはループバック `127.0.0.1:53682` + PKCE）。
3. 6 か月使われない OAuth クライアントは自動で削除される。
