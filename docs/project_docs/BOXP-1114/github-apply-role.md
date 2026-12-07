# BOXP-1114: github target 専用の apply ロール（CD-04、案 A）

PR① の初版の codex review（P1）: apply job に `environment: github-terraform-apply` を付けると OIDC の sub が
`repo:boxp/arch:environment:github-terraform-apply` になり、既存の apply ロール（sub は main の ref だけを信頼）を引き受けられない。
本人判断は案 A（専用ロールの新設・本番反映を承認、reply_id=5e605612）。

- `terraform/aws/tfaction/github_apply_role.tf` に `GitHubActions_Terraform_GitHub_terraform_apply` を新設。
  - 信頼: sub = `repo:boxp/arch:environment:github-terraform-apply`（main だけが使える environment）、加えて
    `job_workflow_ref = boxp/arch/.github/workflows/apply.yaml@refs/heads/main`（承認より狭める方向の追加条件）。
  - 権限: `tfaction-state` の `terraform/github/` 配下の state の読み書き・lock ファイル削除と、バケット `tfaction-state` の ListBucket（prefix 条件なし）、
    plan バケットの `tfaction_plan/*/terraform/github/*` の GetObject だけ。管理者権限は付けない。
  - ListBucket に prefix 条件を付けない理由: 初回 apply では state がまだ無く、S3 backend の GetObject/HeadObject（s3:prefix を持たない要求）は
    ListBucket が許可されている時だけ 404（空の state）になり、そうでなければ 403 で `terraform init` が失敗する（PR #16385 の codex review P1）。
    ListBucket で見えるのはキー名だけで、他 target の state の中身は読めない（GetObject は `terraform/github/*` のみ）。
  - tfmigrate は github target では使わない（history バケットの権限を付けない）。
- plan バケットの bucket policy の「apply 以外の読取拒否」の例外に新ロールを足す（`apply_role_arns`）。新ロールの読取範囲は
  自身の identity policy で github target の plan だけに絞る。既存の管理者 apply ロールの信頼は変えない。
- PR の分け方: `tfaction-root.yaml` は CI 定義扱いで、CI 定義を変える PR では terraform plan が動かない（ci-definition-guard）。
  そこでこの PR は IAM と bucket policy だけにし、merge → `terraform/aws/tfaction` の apply でロールを本番に入れる。
  github target group の apply 系ロールを新ロールへ向ける変更は PR① (#16382) に置き、この PR の apply 後に merge する。
  github target はまだ無い（PR② で追加）ので、ロールが無いまま github target の apply が走ることはない。
- 検証: `tests/plan-file-s3/test-policy.sh` に G1〜G8（CD-04 から導いた期待値: github plan は読める・他 target の plan は
  読めない・書けない・非 TLS は拒否・既存 apply ロールは従来どおり・信頼条件は environment の sub のみ）を追加し、
  origin/main の定義では失敗、変更後は全件 pass を確認。Terraform の妥当性は PR の CI plan（terraform/aws/tfaction）で確認する。
- Lean / TLA+: IAM の静的な許可判定で、状態機械や並行の規則は無いため不要。期待値はテストで直接確かめる。
