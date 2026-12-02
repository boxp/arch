# terraform/google/personal-mode-app

Longhorn の Google Drive バックアップ試験（BOXP-891）で使う OAuth クライアントを置く Google Cloud プロジェクト
`personal-mode-app` （実 ID `starry-minutia-516500-h5`、番号 `706050550888`）を Terraform で管理する（BOXP-891 TD-01）。ディレクトリ名は表示名に合わせている。本番バックアップ（S3）・Drive Broker とは無関係。

本人がバックアップ先 Drive のアカウントで Personal mode として作った（2026-12-02 本人承認）。
旧方針の `boxp-longhorn-drive`（[`../longhorn-drive`](../longhorn-drive)）を「外部＋本番」にする手順は採らず、
そちらのプロジェクト・state は変更しない。

## Terraform で管理するもの

| 対象 | 方法 |
| --- | --- |
| プロジェクト `starry-minutia-516500-h5`（表示名 `personal-mode-app`） | 本人が作成済み。`import` で取り込む（新規作成・削除しない。`prevent_destroy`） |
| API の有効化 | `drive.googleapis.com` だけ（課金が発生する資源は作らない） |
| 請求先 | 管理しない（`ignore_changes = [billing_account]`）。追加課金なし |

state は他と同じ S3（`tfaction-state`）。秘密は入らない（プロジェクトと API の状態だけ）。
OAuth クライアントの ID・シークレットはここにも state にも置かない。

## 実体の照合（import 時）

- 本人申告のプロジェクト番号の候補は `706050550888`（クライアント ID の先頭の数字から）。
- 実 ID は本人の Cloud Shell 照会で番号 `706050550888` → `starry-minutia-516500-h5`（ACTIVE）と確認済み（BOXP-902）。表示名 `personal-mode-app` は ID ではない。
- CI plan の import 結果（`number`）と `project_number` 出力で照合する。一致しない・`name` に差分・削除や再作成が出たら apply しない。

## 反映結果

- PR #15974 の plan（run 46791506603）: `number = 706050550888` で本人申告と一致、`name` 差分なし。`1 to import, 1 to add, 0 to change, 0 to destroy`（追加は `drive.googleapis.com` だけ）。
- merge 後の apply（run 46791975979、2026-12-02）: `Resources: 1 imported, 1 added, 0 changed, 0 destroyed`。
- この README 更新 PR の plan で差分なし（`No changes`）を確認する。

## CI の認証

共通基盤（[`../README.md`](../README.md)）の `tfaction-plan` / `tfaction-apply`（`boxp-terraform-ci`）を使う。
このプロジェクトへの付与は BOXP-902 で本人が `grant-project.sh starry-minutia-516500-h5` により実施・読戻し済み（plan=`roles/viewer`、apply=共通ペアの役割）。
このディレクトリで Terraform が作るのは API の有効化だけ。

## コード化しないもの

同意画面とデスクトップ アプリの OAuth クライアントはコンソールでしか作れない（根拠は [`../longhorn-drive/README.md`](../longhorn-drive/README.md)「コード化しないもの」）。
このプロジェクトでの本人の確認点（ID・シークレットはチャット・票・Git に貼らない。同意ページにだけ入れる）:

1. 「データアクセス」のスコープが `https://www.googleapis.com/auth/drive.file` だけであること。
2. 「クライアント」の種類が **デスクトップ アプリ**であること（同意ページはループバック `127.0.0.1:53682` + PKCE）。
3. 6 か月使われない OAuth クライアントは自動で削除される。
