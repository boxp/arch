# BOXP-1155: Codex レビューの usage 記録に非機密メタデータを残す（INC-14 AI-1）

## 目的

`codex-review-*-usage.jsonl`（成功・失敗の両方）に、原文を含まない非機密メタデータを残し、セッション記録（数 GB）を読まずにモデル別・CLI 版別の失敗率を比べられるようにする。AI-2（BOXP-1156）がこの記録を読む。

## 仕様

Obsidian vault `Projects/task-board-review-command-failure/spec.md` の節「usage 記録の非機密メタデータ（BOXP-1155、INC-14 AI-1）」（例 U1〜U6）。

## 変更

- `task_board_runner.bb`: `record-codex-review-usage!` を schema `codex-review-usage/v1` にし、`reviewer`・`head_sha`・`attempt_on_head`・`model`・`reasoning_effort`・`cli_version`・`model_requests`・`session_usage`・`last_request_input_tokens`・`tool_calls`・`failed_commands`・`started_at`・`review_failure_code`・`session_status` を追加。不明な新項目は省略（BOXP-1156 CD-01 の取り決め: `model` と `review_failure_code` はトップレベル）。既存項目は不変。
- 出どころ: codex のセッション記録（`session_meta.cli_version`、`turn_context.model/effort`、`token_count`）、`codex exec --json` の `item.completed`、渡した `--model`/`model_reasoning_effort`、同じ票の run ディレクトリの既存記録。
- 原文（会話・コマンド・出力・メッセージ・パス）と `response_id` は記録しない。文字列は形を検査してから入れる。

## テスト

- 新規 `tests/codex-workspace/task-board-review-usage-metadata-test.bb`（例 U1〜U6、実装前に 27 件失敗を確認）。
- 既存 `task-board-runner-test.sh` の「usage にモデル名を含めない」(BOXP-385) 検査を、指定モデルが入ることの検査に置き換え（本票の要求による意図的変更）。
- 読み手 `run_join.py`（`usage`/`usage_status`）、`langfuse_exporter.bb`（`thread_id`）のテストが通ること。

## Lean / TLA+

使わない。記録内容を入力から抜き出す入出力関数で、順序や状態遷移の規則が無い。`attempt_on_head` は既存行を数えるだけで、並行 run の同時書込は既存の排他に任せる。

## 配備後の確認

配備後に自然に発生した通常レビュー 1 件の usage 記録に項目が入っていること、原文が入っていないことを確認する（確認のためだけのレビュー投入はしない）。
