# BOXP-991 TD-02: 現行 CI だけが plan 用 AWS ロールを引き受けられる切替（A案）の準備

仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §13（A1〜A8、例 T1〜T13・Q15〜Q17・O1〜O3）。
承認範囲: CD-02（設計・テスト・確認用 PR まで）。本番のマージ・apply、PR #16088 の変更/マージ/クローズ、
過去成果物の削除、資格情報の変更、旧 run の再実行はしない。

## 課題

INC-10 の後始末として、旧定義（plan json/binary を公開 Artifacts に上げる）の run が今も plan できる経路が 2 つある。

- R27: 切替前に切られたブランチを base にした PR（`pull_request_target` で base 側の旧定義が動く）
- R28: 切替前 run の Re-run（元の run の定義で動く）

どちらも plan 用ロール `GitHubActions_Terraform_AWS_terraform_plan`（信頼条件 `sub` = `repo:boxp/arch:*`）を引き受けられる。
PR #16088 の別 workflow ガードは事後 cancel なので、成果物が先に上がる競合を閉じられない（レビュー P0）。

## 識別の方法

- AWS STS は GitHub OIDC の `job_workflow_ref` を条件に使える（`event_name`・`job_workflow_sha` は使えない）。
- `sub` は `pull_request` と `pull_request_target` で同じなので区別できない。
- `wc-plan.yaml@refs/pull/*/merge` だけでは、切替 feefbf6af（12/03）〜全展開 #16084（12/04 00:24Z）の
  `pull_request` run の Re-run を止められない（当時の定義は root に `plan_file_s3` がない。該当定義のブランチ 51 本）。
- そこで plan job の reusable workflow を**切替後の定義にしかない名前** `wc-plan-private.yaml` にし、
  新ロールは `sub` = `repo:boxp/arch:pull_request` かつ
  `job_workflow_ref` like `boxp/arch/.github/workflows/wc-plan-private.yaml@refs/pull/*/merge` だけを信頼する。

## 段階

| 段階 | 内容 | 本番への影響 | 切り戻し |
|---|---|---|---|
| P1（本 PR） | 新ロール `..._terraform_plan_v2`・`..._tfmigrate_plan_v2`（権限は旧ロールと同じ）、バケット書き込み例外に新 plan ロールを追加 | なし（新ロールは誰も使わない。旧ロール・CI は不変） | revert |
| P2 | `wc-plan.yaml` → `wc-plan-private.yaml` 改名と参照更新、`tfaction-root.yaml` の plan/tfmigrate plan ロール ARN を新ロールへ（CI 定義変更なので本人確認後マージ） | PR plan が新ロールで動く | revert PR（旧ロールはまだ信頼している） |
| P3 | モジュールの `assume_role_policy_pr_conditions` を `sub` = `repo:boxp/arch:ref:refs/heads/main` のみに、旧 plan ロールの S3 書き込みを外す | R27/R28 の旧定義はどのロールも引き受けられず plan しない | 条件を戻す PR（その PR の plan は新ロールで動く） |

P2 で確認すること: `terraform/tailscale/lolice/wif.tf` の `job_workflow_ref`（`wc-plan.yaml@refs/pull/*/merge`）は
停止中 target（spec §8）の識別子なので、P2 で同時に直すか再開時に直すかを本人に確認する。

## 既存の plan・非公開 S3 受け渡しへの影響

- 鍵・メタデータ artifact・apply の読み取り（apply ロールだけ）は変えない。
- P1〜P2 はバケット書き込み例外が旧・新 plan ロールの 2 つ。P3 で旧ロールを外す。
- P2 前に作られた run の Re-run は P3 後に plan が失敗する（fail-closed）。push し直せば新定義で動く。
- 新ロールや S3 が壊れて CI で直せない最悪時は spec R30 の手動復旧。

## テスト（期待値は spec §13 から）

- `tests/plan-file-s3/test-plan-role-trust.sh`（新規）: T1〜T13 を簡略化評価器で確認、A3〜A5 の設定値を確認。
  実装前は失敗（テンプレートなし）、実装後は全件成功。変異: 名前を `wc-plan.yaml` に戻すと A3/T1/T3/T12、
  `@refs/pull/*/merge` を `*` にすると T13、`sub` 条件を消すと T10、`aud` 条件を消すと T9 が失敗。
- `tests/plan-file-s3/test-policy.sh`: Q15〜Q17 を追加（新 plan ロールの書き込み許可・読み取り拒否、
  新 tfmigrate plan ロールの書き込み・読み取り拒否）。実装前は Q5/Q15 と未展開変数で失敗。
  ついでに評価器の glob が `.` を正しく escape していなかった不具合を直した（既存パターンには `.` がなく結果は不変）。
- Lean/TLA+: 不要。信頼条件は claim の組から許可/拒否を返す静的な述語で、直接テストで足りる。段階は人が一度ずつ行う手順。

## 限界

- 評価器は実 AWS ではない。実際の引き受けは P2 後の PR の plan 成功（T1）で確認する。
  T2〜T4 の拒否を実 run で確かめるには旧 run の再実行が要るので行わない（CD-01）。

## 信頼条件が保証する範囲（レビュー P2 を受けて明記）

- AWS（IAM 信頼条件）が保証するのは「`sub` = `repo:boxp/arch:pull_request` かつ plan job の reusable workflow が
  `wc-plan-private.yaml` で、ref が PR の merge ref」であることだけ。これで旧定義（R27/R28）とは区別できる。
- 「承認済みの CI 定義か」「base が `main` か」「同一リポジトリのブランチか」は AWS では見ない。引き続き GitHub 側
  （`ci-trust-decision.sh` の CI 定義変更ガード・fork PR 拒否、`main` の ruleset、fork PR には OIDC の書き込み権限がない
  GitHub の既定）に依存する。新ロールはこの GitHub 側の制約を緩めず、旧ロールより信頼範囲を狭めるだけ。
- fork PR からの引き受けは、実リポジトリでの証跡を取っていない（未確認）。`ci-trust-decision.sh` が fork の
  `terraform/**` 変更を失敗にする前提で、旧ロールと同じ扱い。

## P1 マージ前の確認事項（TD-03、CD-03）

1. PR #16097 の最新 head で CI 全成功、codex レビュー P0/P1 なし。
2. plan（`terraform/aws/tfaction`）が「追加 9・変更 1（バケットポリシーの書き込み例外に新 plan ロールを追加）・削除 0」のまま。
   旧ロール・apply ロール・CI 定義は不変。新ロールは P2 まで誰も引き受けない。
3. レビュー P2 のうち P1 に効くものを修正済み: モジュール作成ポリシーへのアタッチメントに `depends_on = [module.aws]`
   （空環境からの復旧時の順序）、A5 をアタッチメントの実値の完全一致で検査、Q15〜Q17 の書き込み許可ロールを
   Terraform コード（`plan_role_arns`・put ポリシーの付与先）から読む。
4. apply 後の確認（本番変更はこの apply のみ）: main の apply が成功し、`GitHubActions_Terraform_AWS_terraform_plan_v2`・
   `..._tfmigrate_plan_v2` が存在、旧 plan ロールの PR plan が引き続き成功すること（以後の任意の Terraform PR）。
5. 切り戻し: revert PR を main にマージ → apply で新ロールとバケット例外の追加を削除（旧ロールは無関係）。

## P2 以降の手順（P1 承認範囲外、別途本人確認）

- P2 の切替確認は **Terraform plan と tfmigrate plan の両方**で行う: 同じ PR（または tfmigrate を含む検証 PR）で
  plan job が `..._terraform_plan_v2`、tfmigrate plan job が `..._tfmigrate_plan_v2` を引き受けたことを
  ジョブログの assumed role（CloudTrail の AssumeRoleWithWebIdentity でも可）で確認するまで P3 に進まない。
- Tailscale `terraform/tailscale/lolice/wif.tf` の `job_workflow_ref`（`wc-plan.yaml@...`）は、現行ガードが CI 定義と
  `terraform/**` の同時変更を拒否するため **P2 と別 PR** にする。順序: (a) P2 前に wif.tf を新旧両方の参照を許可する形へ
  変える PR、(b) P2、(c) 旧参照を外す PR。target は停止中（spec §8）なので、再開時に新参照へ切り替えるだけでもよい（本人選択）。

## P2: PR の plan を新ロールへ切り替える（TD-05、確認用 PR まで）

P1（#16097）は 2026-12-04T04:04Z マージ・apply 済み（新ロール 2 つが存在、旧ロールでの PR plan 継続も確認済み）。
仕様: spec §13.1（B1〜B5、例 U1〜U11）。承認範囲: 確認用 PR・通常 CI・レビューまで。マージ・本番切替、
Tailscale WIF、#16088、旧 run 再実行・削除・資格情報交換はしない。

変更:
- `.github/workflows/wc-plan.yaml` → `wc-plan-private.yaml`（中身は同じ、改名のみ）。`wc-test.yaml` の `uses`、
  `actions.lock` の鍵、停止ガードのテストの既定パス、コメント・ドキュメント（CLAUDE.md・docs/project-spec.md）を追従。
- `tfaction-root.yaml` の全 target group（aws/cloudflare/github/tailscale/google）で plan・tfmigrate plan の
  ロールを `..._terraform_plan_v2`・`..._tfmigrate_plan_v2` へ。apply 側は不変。
- 変えないもの: `tailscale-wif-plan.yaml`（main の dispatch・旧ロール）、`terraform/tailscale/lolice/wif.tf` と
  Tailscale one-shot 検査の `wc-plan.yaml` 参照（Tailscale WIF は対象外。tailscale/lolice の PR plan は §8 で
  停止中で認証前に止まるので影響なし。再開時に wif.tf を新名へ追従）。

テスト: `tests/plan-file-s3/test-plan-role-switch.bb`（U1〜U11）。実装前は 16 件失敗、実装後は全件成功。
変異: wc-test の参照を戻す → U3/U4、ARN を 1 つ戻す → U5、apply ロールを変える → U7、v2 ロール名を変える → U8 が失敗。
既存の test-plan-role-trust.sh・test-policy.sh・test-root-config.bb・停止ガード・Tailscale one-shot・
ci-trust-decision のテストも成功。Lean/TLA+: 不要（設定値の対応で、状態・順序の規則がない）。

この PR 自身は CI 定義変更なので privileged plan が走らず、新ロールの実引き受けは PR の CI では確かめられない。

マージ後の確認（本人確認後、承認範囲外）:
1. 次の Terraform PR で plan job が `..._terraform_plan_v2` を引き受け、plan 成功と `S3: ok`。
2. tfmigrate を含む PR（または検証 PR）で `..._tfmigrate_plan_v2` の引き受け。
3. 失敗時は本 PR の revert PR（旧ロールはまだ PR を信頼している。revert PR も CI 定義変更のみで status-check は通る）。
4. 両方確認できるまで P3（旧ロールの信頼を main に縮小）に進まない。

## P3: 旧 plan ロールの信頼を main に限り、S3 書き込みを外す（TD-07、CD-06）

承認範囲（CD-06）: 確認用 PR、通常 CI・レビュー後のマージ・本番 apply、反映後の検証。Tailscale WIF・#16088・検証用ブランチ/ラベルや既存成果物の削除・旧 run 再実行・資格情報交換は対象外。仕様: spec §13.2（C1-C5、O1-O9、O3/O3b/O3c）。

変更:
- `iam.tf`: モジュール変数 `assume_role_policy_pr_conditions` に `policies/plan_role_old_trust_conditions.json`（`aud`=`sts.amazonaws.com` かつ `sub`=`repo:boxp/arch:ref:refs/heads/main`）を渡す。旧 `terraform_plan`・`tfmigrate_plan` の 2 ロールだけが対象（モジュールの PR 用信頼ポリシー）。
- `plan_file_s3.tf`: 旧 plan ロールの inline policy `put-plan-file` を削除し、バケットポリシーの書き込み例外を新 plan ロールだけにする。
- CI 定義は変えない（この PR の plan を特権 job で走らせるため）。main の `tailscale-wif-plan.yaml`（workflow_dispatch、旧 terraform plan ロール）は main の信頼で動き続ける。

期待する plan（terraform/aws/tfaction）: 変更 = 旧ロール 2 つの `assume_role_policy`・バケットポリシー、削除 = 旧ロールの inline policy 1 つ、追加なし。これ以外が出たら止める。

テスト（期待値は spec §13.2 から、実装前に失敗を確認）: `tests/plan-file-s3/test-plan-role-trust.sh`（O1-O9、C1）、`tests/plan-file-s3/test-policy.sh`（O3/O3b/O3c、R26 は新ロールの付与で検査）。

反映後の確認:
1. main apply 成功、変更が上記だけ。
2. 新ロールによる Terraform・tfmigrate の PR plan と plan_meta の S3 保存が続く（マージしない検証 PR）。
3. 旧ロールの PR からの引き受け拒否: 同じ検証 PR で 1 target の `tfaction.yaml` の plan ロールを旧ロールにして、AssumeRoleWithWebIdentity が拒否されることを見る（旧 run の再実行はしない）。
4. 旧ロールの S3 書き込み不可: 引き受け自体ができないこと（3）と、apply ログで inline policy 削除・バケットポリシー更新を確認。
5. 秘密値・plan 本体は取得・掲載しない。検証 PR はマージせずクローズ（ブランチ・ラベルは削除しない）。

切り戻し: この PR の revert PR（Terraform のみ。revert PR の plan は新ロールで動く）。

Lean/TLA+: 不要。claim から許可/拒否を返す静的な述語とポリシー値の変更で、状態・順序・並行の規則がない。
