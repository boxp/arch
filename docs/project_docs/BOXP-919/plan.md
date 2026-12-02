# BOXP-919: Task Board runner の PR レビューゲートを GPT-6.2 Sol に切り替える

## 目的
家経由の本人承認のもと、Task Board runner の PR レビューゲート（`run-codex-review!`）だけを、既定ルート `gpt-6.1-terra` から `gpt-6.2-sol` に切り替える。経路は BOXP-881 と同じ既存 Codex サブスクリプション（ChatGPT ログイン）。

## 変更
1. `task_board_runner.bb`: `codex-review-model`（`gpt-6.2-sol`）と `codex-review-model-profile-args` を追加し、`run-codex-review!` はこれを使う。`CODEX_TASK_BOARD_MODEL` / `CODEX_TASK_BOARD_PROFILE` が設定されていれば従来どおりそちらを優先する。
2. runner 自己テスト: レビューゲートの既定モデル・空の上書き・上書きありの 3 例と、既定 `codex` ルートが `gpt-6.1-terra` のままであることを確認。
3. `task-board-runner-test.sh`: 上書きなしの tick で、レビューゲートの codex 呼び出しが `--model gpt-6.2-sol`、直接担当の codex 呼び出しが `--model gpt-6.1-terra` であることを確認するケースを追加。

## 変えないもの
レビューのプロンプト・P0/P1 判定基準・入力（diff と review context）・権限・`--cd`、停止・予算ルール、`assignee->model`（直接担当）、`delegate.py`（委譲）、Claude ルート、novel-board、コハコ人形表。新規課金・別アカウントなし。推論レベルは従来どおり Codex 設定の既定（medium、Sol が対応）。

## 仕様・モデル
設定値（レビューゲートのモデル名）の切替のみで、順序に依存する状態遷移や新しい規則はない。Lean / TLA+ は不要。期待値はチケットの受入条件（gpt-6.2-sol）から取り、テストを先に変更して失敗を確認してから実装した。

## 検証
- 自己テスト `bb task_board_runner.bb test`（CODEX_TASK_BOARD_* を外した環境）exit 0。
- `TASK_BOARD_TEST_ONLY` で新ケースと既存のレビューゲートのモデル/usage ケースが通過。
- 配備後: 実 PR のレビューゲート実行の `codex-review-*-usage.jsonl` の `thread_id` から Codex セッションログを引き、`turn_context` のモデルが `gpt-6.2-sol` であることを確認する。

## 切り戻し
`codex-review-model` を `gpt-6.1-terra` に戻す（または本 PR を revert）して再配備。緊急時は runner の環境変数 `CODEX_TASK_BOARD_MODEL` でも上書き可能（ただし直接担当にも効く）。
