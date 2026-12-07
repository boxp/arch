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

PR① の初版の codex review（P1）: apply job に `environment: github-terraform-apply` を付けると OIDC の sub が
`repo:boxp/arch:environment:github-terraform-apply` になり、既存の apply ロール（sub は main の ref だけを信頼）を引き受けられない。
本人判断は案 A（専用ロールの新設・本番反映を承認、reply_id=5e605612）。

- `terraform/aws/tfaction/github_apply_role.tf` に `GitHubActions_Terraform_GitHub_terraform_apply` を新設。
  - 信頼: sub = `repo:boxp/arch:environment:github-terraform-apply`（main だけが使える environment）、加えて
    `job_workflow_ref = boxp/arch/.github/workflows/apply.yaml@refs/heads/main`（承認より狭める方向の追加条件）。
  - 権限: `tfaction-state` の `terraform/github/` 配下の state の読み書き・lock ファイル削除・その prefix の ListBucket と、
    plan バケットの `tfaction_plan/*/terraform/github/*` の GetObject だけ。管理者権限は付けない。
  - tfmigrate は github target では使わない（history バケットの権限を付けない）。
- plan バケットの bucket policy の「apply 以外の読取拒否」の例外に新ロールを足す（`apply_role_arns`）。新ロールの読取範囲は
  自身の identity policy で github target の plan だけに絞る。既存の管理者 apply ロールの信頼は変えない。
- `tfaction-root.yaml` の github target group の apply 系ロールを新ロールへ向ける。
- 反映順: この PR を merge すると `terraform/aws/tfaction` の apply でロールと bucket policy が本番に入る。github target は
  まだ無い（PR② で追加）ので、ロールが入る前に github target の apply が走ることはない。
- 検証: `tests/plan-file-s3/test-policy.sh` に G1〜G8（CD-04 から導いた期待値: github plan は読める・他 target の plan は
  読めない・書けない・非 TLS は拒否・既存 apply ロールは従来どおり・信頼条件は environment の sub のみ）を追加し、
  origin/main の定義では失敗、変更後は全件 pass を確認。Terraform の妥当性は PR の CI plan（terraform/aws/tfaction）で確認する。
- Lean / TLA+: IAM の静的な許可判定で、状態機械や並行の規則は無いため不要。期待値はテストで直接確かめる。
