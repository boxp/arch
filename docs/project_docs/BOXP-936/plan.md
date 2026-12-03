# BOXP-936: test.yaml の pull_request_target 暫定許可の前提となる同一repo限定ゲート

## 判断（2026-12-03）

- event policy は **有効化しない**（本PR時点）。
- 理由: main の test.yaml には外部 fork PR を除く条件が無く、wc-test / wc-plan などが PR の merge commit を
  checkout して `APP_PRIVATE_KEY`・`CLOUDFLARE_API_TOKEN`・`id-token: write` 付きで実行する。
  公式文書上、event policy の条件は `workflow_path` だけで fork / 同一repo を区別できず、
  `restrict_actions_actors` が評価する actor・再実行時の扱い、fork 承認設定が pull_request_target に効くかは記載が無い。
  よって「ファイル単位の許可」「起動者制限」だけでは fork 由来コードが秘密へ届かないことを確認できない。

## 最小の追加対策（本PR）

- test.yaml 先頭に `trust-gate` job を追加。`github.event.pull_request.head.repo.full_name == github.repository`
  のときだけ成功し、fork（削除済み fork で head.repo が null の場合を含む）なら失敗する。checkout・secret・token なし。
- 他のすべての job は trust-gate に（直接または path-filter 経由で）依存する。fork PR では権限付き job は一切起動せず、
  `status-check` は `failure()` で失敗するので fork PR はマージ不可のまま（skip=通過扱いにならない）。
- 再実行は同じイベント payload で判定されるため、承認・再実行経由でも同じ結論になる（起動者に依存しない）。
- 検査: `.github/scripts/test-pr-target-trust-gate.bb`（構造検査。main の定義では失敗、本PRで成功を確認済み）。

## 残る判断（Owner）

pull_request_target は main の定義で走るため、このゲートは **マージ後にしか効かない**。本PR自身の status-check を出すには
先に policy を有効化する必要があり、マージまでの間は main（ゲート無し）の定義が動く窓が残る。

- 案A: policy を `workflow_path: .github/workflows/test.yaml`・`restrict_action_events: [pull_request_target]`・
  `restrict_actions_actors: [boxp, renovate, boxp-tfaction]` で作成 → 本PRへ新規イベント → status-check 成功を確認してマージ。
  窓の間は fork PR への reopen / push 等の操作をしない。actor 評価の仕様は未記載なので窓の安全は「確認済み」ではなく「受容」。
- 案B: 暫定許可を見送り、BOXP-934 の恒久移行（pull_request 化）を優先する。
- 必須チェック迂回・ruleset bypass は行わない。

## 例外の撤去条件と手順

BOXP-934 の移行で test.yaml が pull_request_target を使わなくなった時点で、
`DELETE /repos/boxp/arch/actions/policies/{id}` で policy を削除し、`GET` で 0 件を読み戻す。

Lean / TLA+: 不使用（ワークフロー設定の変更で、状態機械として述べる規則が無いため。構造検査と判定ロジックの直接試験で確認）。
