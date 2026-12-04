# BOXP-991: INC-10 旧経路（旧ブランチ・旧 run）の再公開防止

障害正本 INC-10（AI-2）。BOXP-990 の棚卸し（Obsidian `Projects/arch-required-ci-migration/inc10-exposure-followup-BOXP-990`）の残経路のうち、
削除・資格情報交換・OIDC 信頼条件変更・旧ブランチ削除をせずに閉じられる部分を扱う。

## 問題

plan ファイルの非公開 S3 受け渡し（BOXP-978、#16069/#16068/#16084）後も、次の二つは旧設定（`plan_file_s3` なし）の
workflow で plan json/binary（SSM の現在値を含みうる）を公開 Artifacts に上げうる。今は運用（しない）だけで止めている。

- R28: 切替前に作られた test run の Re-run（30 日の期限まで。2027-01-02 頃まで）
- R27: 切替前に切られたブランチを base にした PR（旧ブランチが残る限り）

## 対応

- `legacy-plan-run-guard.yaml`: `workflow_run`（既定ブランチの定義で動く）で test.yaml の run（今の名前 `test`・旧名 `pull_request_target`）を見張る。
  - `created_at` が全展開 #16084 のマージ（2026-12-04T00:24:38Z）より前 → cancel（R28）
  - 紐づく PR の base が main 以外 → cancel（R27）／PR が分からない → cancel（fail-closed）
  - `completed` で、この attempt が plan json/binary 成果物を上げていたら ID と名前だけ出して失敗（通知）。**削除しない**。
- 判定は `.github/scripts/legacy-plan-run-guard/decide.sh`（入出力関数）、動作は `guard.sh`。
- テスト: `tests/legacy-plan-run-guard/decide-test.sh`（仕様の例 L1〜L9）・`guard-test.sh`（偽 gh で G-a〜G-i）。CI は `test-legacy-plan-run-guard.yaml`。
- 仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §12。

## しないこと

run・成果物・ブランチの削除、Re-run、資格情報交換、OIDC/IAM 変更、test.yaml の変更。

## 限界

- requested から cancel までの数十秒に旧 run が plan を終える競合はゼロではない（completed 検査で見える化）。
- Re-run で `workflow_run` が起きること、旧名 `pull_request_target` が既定ブランチに無い名前でも照合されることは GitHub 仕様依存。
  マージ後に切替後の plan のない run を 1 件 Re-run し、ガードの起動と `allow` を確かめる（旧 run は再実行しない）。旧名側は実 run で確かめない（確かめるには旧 run の再実行が要るため）。
- Lean/TLA+: 不要（時刻と base 一覧の入出力関数。並行は GitHub の起動遅延が本質でモデル化しても表せない）。

## マージ後の確認

1. 切替後に作られた、plan のない PR の test run を 1 件 Re-run → ガード run が起動し `decision: allow`。
2. 以後、ガード run の失敗（completed 検査）を INC-10 の監視対象にする。
