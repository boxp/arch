# BOXP-1153: Task Board の通常 Codex レビューを Terra に戻す

## 目的
Task Board の必須 Codex レビュー（PR レビューゲート）のモデルだけを `gpt-6.2-sol` から `gpt-6.1-terra` に戻す（BOXP-919 / arch#15999 の逆操作）。

## 変更範囲
- `docker/codex-workspace/task-board/task_board_runner.bb`: `(def codex-review-model ...)` を `gpt-6.1-terra` に、コメントを更新（ロールバック先は `gpt-6.2-sol`）。
- 内蔵テスト（既定・空 env の期待値）、`tests/codex-workspace/task-board-runner-test.sh` の BOXP-919 ケース（名前を `..._terra_model_by_default` に変更、ケース一覧も更新）、`task-board-review-history-test.bb` の「レビューモデルのまま」の期待値を `gpt-6.1-terra` に。

## 変更しないもの
- `assignee->model`（codex/codex-sol/codex-full/codex-astra/codex-mini）、`claude-review-model`、`delegate.py`、kohako-studio、Hermes の設定、Claude 指定（BOXP-1143 の規則）。
- `CODEX_TASK_BOARD_MODEL` / `CODEX_TASK_BOARD_PROFILE` による上書き。

## 確認
- 先に期待値だけ変えて失敗（内蔵テスト 2 件・シェルテスト 1 件・history テスト 1 件）を確認 → 定数変更で pass。
- `gpt-6.1-terra` は codex-cli 0.174.0 の models_cache（2026-12-08T12:38:39Z 取得）に正式 ID として存在。
- Lean/TLA+: 定数 1 行の設定変更で状態遷移・順序の規則が増えないため使わない。既存の直接テストで確かめる。

## 配備後
- image 配備後に `/opt/codex-workspace/task-board/task_board_runner.bb` の定数を確認。
- 無関係な通常 PR の Codex 静的レビュー 1 件の保存済み記録で実効モデル `gpt-6.1-terra` を確認（確認用の再投入はしない）。
- その後 BOXP-1136（arch#16411）・BOXP-1144（lolice#1798）の現 head・最新停止・残る条件を照合し、claude 指定【承認】の【取消】が本人経路で必要な旨をコハコへ引き継ぐ。
