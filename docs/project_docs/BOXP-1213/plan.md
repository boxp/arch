# BOXP-1213: Task Board Runner の codex-astra を GPT-6.3 Astra へ更新する

## 目的
担当 `codex-astra` のモデルを `gpt-6-astra` から `gpt-6.3-astra` に更新する。既存の Codex サブスク (ChatGPT 認証) だけを使い、従量 API・追加課金・権限追加はしない。他の担当モデル、レビュー経路、Hermes の既定は変えない。

## 事前確認 (2026-12-12, run workspace 内)
- 現行の codex-cli 0.175.0 + 既存の ChatGPT 認証: `gpt-6.3-astra` は `The 'gpt-6.3-astra' model is not supported when using Codex with a ChatGPT account.` で拒否された。モデルカタログにも出ない。`gpt-6-astra` は `PONG` を返した。
- codex-cli 0.177.3 (npm 最新) + 同じ認証: `gpt-6.3-astra` が reasoning low / high どちらでも `PONG` を返した。カタログに `gpt-6.3-astra` (「Our most capable and intuitive model.」) が出る。
- このため CLI の更新が前提条件になる。

## 変更
1. `docker/codex-workspace/Dockerfile`: `CODEX_VERSION` を 0.175.0 から 0.177.3 に上げる (Renovate がいつも出すのと同じ種類の更新)。codex-armv7 は対象外。
2. `task_board_runner.bb`: `assignee->model` の `codex-astra` を `gpt-6.3-astra` にし、ポリシー文言・コメント・固定値テストもそろえる。推論レベル (low/medium/high) は変えない。
3. テスト (`task-board-runner-test.sh`) の期待値を `gpt-6.3-astra` に更新する。
4. Hermes の obsidian-task-board skill の担当とモデルの対応表 (文書だけ) を更新する。
5. `scripts/ai-observability/run_join.py`: `gpt-6.3-astra` を `codex-astra` として集計するよう追加する (旧エントリは残す)。

## 対象外
Novel Board runner、kohako-studio の表示、delegate.py、レビュー経路、他の担当のモデル、Hermes の既定モデル。

## 仕様駆動・Lean・TLA+
設定値 (モデル ID と CLI バージョン) の差し替えだけで、状態遷移の規則は増えない。そのため Lean と TLA+ は使わない。既存の固定値テストの期待値を仕様 (このチケット) に合わせて更新する。

## 配備後の確認
- codex-workspace の Pod で `codex --version` が 0.177.3 になっていること。
- 実際の Runner で `codex-astra` の run が `--model gpt-6.3-astra` で起動し、正常に終わること。
- Runner が通常どおり動き続けること。

## 切り戻し
`gpt-6.3-astra` が使えなくなった場合は `codex-astra` を `gpt-6-astra` に戻す。CLI は 0.177.3 のままでも `gpt-6-astra` は使える (同じ版で確認済み)。
