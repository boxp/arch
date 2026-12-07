# BOXP-1114: GitHub 設定（boxp/arch・boxp/lolice）を Terraform 管理へ取り込む

設計の正本は Obsidian の `Projects/github-terraform-management/design-BOXP-1113.md`（対象 §4、手順 §5、CI 変更 §7）。
本人判断（設計 §6 判断 1・2）は推奨どおり承認済み: boxp/arch・boxp/lolice 限定の fine-grained PAT を 2 本に分け、
plan 用（Administration 読取）は repository secret `GH_TOKEN_PLAN`、apply 用（Administration 書込）は main だけが使える
environment `github-terraform-apply` の secret `GH_TOKEN_APPLY` に置く（2026-12-07 14:3x UTC に設置を確認）。

## PR の分け方

1. **PR①（この PR）: CI 変更のみ**。Terraform 定義は入れない（CI 定義を変える PR では秘密を使う job が動かないため）。
2. PR②: `terraform/github/arch/` を追加し、9（〜12）資源を `import` ブロックで取り込む。plan は import のみ・作成/変更/削除 0。
3. PR③: `terraform/github/lolice/` で 6 資源を同様に取り込む。
4. PR④: `import` ブロックを削除し、plan 0 差分を確認。

## PR① の変更

- tfaction v2.3.5 の `github_token_for_github_provider` 入力で provider 用 token を渡す。tfaction はこれを terraform / tfmigrate
  コマンドの `GITHUB_TOKEN` にだけ設定するので、tfcmt・github-comment が使う CI App の token と取り合わない（設計 §7-2）。
  `TF_VAR_github_token` 案は、変数値が plan ファイルに残るため採らない（環境変数で渡した provider 設定は plan・state に入らない）。
- 値は `startsWith(matrix.target.target, 'terraform/github/')` のときだけ渡し、他の target（aws/cloudflare/google）には渡さない。
  github target で token が無ければ plan/apply の前に失敗させる（App token へ黙って落ちない）。
- `tfaction-root.yaml` の github target group から、使われていなかった `secrets:`（`GITHUB_TOKEN` へ写す設定）を外し、
  apply 系の job config に `environment: github-terraform-apply` を置く。`apply.yaml` の apply job は
  `environment: ${{matrix.target.environment}}` を持ち、github target の apply だけがその environment で動く。
- plan 用 secret は `test.yaml` → `wc-test.yaml` → `wc-plan-private.yaml` と渡す。`test` job は privileged（main 向けの信頼できる PR）のときだけ動く。

## 秘密の境界（TD-01 の検証項目）

- plan ファイルは root の `plan_file_s3`（BOXP-978）で非公開 S3 に置かれ、`tfplan.json` は公開 Artifacts に上がらない（tfaction v2.3.5 `src/actions/plan/run.ts` の upload 部で確認）。
- token は環境変数で provider に渡るので、plan ファイル・state・tfcmt のコメントに入らない。GitHub Actions はログ上の secret 値を伏せる。
- この target には secret・variable の値・webhook を入れない（設計どおり）。

## 仕様先行の扱い

CI 設定の変更のみで、状態機械や順序の規則を持つ新しい振る舞いは無い。Lean / TLA+ は不要。検証は actionlint・ghalint・
既存の CI スクリプトテスト、PR②の plan（github target で 403 が出ず import のみになること）で行う。

## 追補: github target 専用の apply ロール（CD-04、案 A）

初版の codex review（P1）: apply job に `environment: github-terraform-apply` を付けると OIDC の sub が environment の sub になり、
既存の apply ロール（main の ref だけを信頼）を引き受けられない。本人判断は案 A（reply_id=5e605612）。

- 専用ロール `GitHubActions_Terraform_GitHub_terraform_apply` の IAM 定義は #16385（`terraform/aws/tfaction`）。
  `tfaction-root.yaml` は CI 定義扱いで、CI 定義を変える PR では terraform plan が動かないため PR を分けた。
- この PR では github target group の `terraform_apply_config` / `tfmigrate_apply_config` をそのロールへ向ける。
- merge 順: #16385 を merge し apply でロールが入ったのを確認してから、この PR を merge する。
