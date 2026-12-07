# BOXP-1119: GitHub Terraform の 90 日 PAT を plan/apply 専用 GitHub App へ移行する

正本: vault `Projects/github-terraform-management/credential-rotation-options-BOXP-1114.md`（案B、本人承認済み）。

## 前提（確認済み 2026-12-07）

- BOXP-1114 は Done。arch/lolice の取り込みは現行 PAT で完了し、import 削除後の main apply（run 47889072426）が arch/lolice とも 0 added/0 changed/0 destroyed。

## 方式

| | plan | apply |
|---|---|---|
| App | plan 専用 App | apply 専用 App |
| install 先 | boxp/arch・boxp/lolice のみ | boxp/arch・boxp/lolice のみ |
| App の権限 | Administration: read、Contents: read and write、Metadata: read | Administration: read and write、Contents: read and write、Metadata: read |
| 鍵の置き場 | repo secret `GH_TF_PLAN_APP_ID`・`GH_TF_PLAN_APP_PRIVATE_KEY` | environment `github-terraform-apply`（main のみ）の secret `GH_TF_APPLY_APP_ID`・`GH_TF_APPLY_APP_PRIVATE_KEY` |
| token | job 内で 1 時間の installation token を作る（`repositories: ["arch","lolice"]`、権限を明示） | 同左 |

- plan の Contents: write は、`GET /repos` がマージ設定 9 項目を push 権限のある主体にだけ返すため（BOXP-1114 CD-05〜07 と同じ理由。現行 GH_TOKEN_PLAN と同じ権限）。
- apply の Contents: write は、apply 後の再読込でマージ設定が欠けて state がずれないようにするため。
- token は `github_token_for_github_provider` にだけ渡す（terraform/tfmigrate コマンドの GITHUB_TOKEN のみ）。github target 以外では token を作らない。App 情報が無ければ plan/apply 前に失敗させる（fail closed）。
- 既存の CI App（`APP_ID`）の権限は変えない。案 C/D は対象外。

## 手順

1. 本人: App を 2 つ作成し arch・lolice のみに install、鍵を上記の置き場へ登録（値は記録しない）。
2. CI PR（本 PR）: PAT 参照を App token 生成に置き換える。1 の完了後に merge。
3. 確認 PR: `terraform/github/{arch,lolice}/provider.tf` のコメント更新で plan を走らせ、両 target が 0 差分（403 なし）。merge 後の main apply が 0 changed、続く plan も 0 差分。apply App の鍵が PR の job に届かないこと（environment secret）を確認。
4. 本人: PAT 2 本を失効し `GH_TOKEN_PLAN`・`GH_TOKEN_APPLY` を削除。新方式の確認が終わるまで失効させない。

## 止める条件

App の権限で 403 が出る、user 所有リポジトリで App 権限が足りない、分離が保てない構成になる。いずれも実行前に本人へ報告する。

## 仕様・形式手法

CI 設定（資格情報の差し替え）のみで、状態や順序の規則を新たに持つ処理が無いため Lean・TLA+ は使わない。確認は実 CI の plan/apply 結果で行う。
