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
