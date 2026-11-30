# BOXP-847: Task Board の重複カード再発の原因究明と恒久対策

## 原因（調査結果、詳細は vault `Projects/task-board-state-reconciliation/BOXP-847-duplicate-cards.md`）

1. 重複カードは Obsidian Sync の行単位 3-way merge で生まれる。runner のカード移動と Hermes pod / Owner 端末の盤書込みが約1秒以内に重なると、移動前と移動後の行が両方残る（BOXP-817 2026-11-29 07:52、BOXP-459 同日 04:03）。
2. runner の `move-card!` は重複を見ると `fail`（`System/exit 1`）を呼ぶ。終了遷移で重複に当たると runner プロセスが終了し、同時に動いていた他票の run（817 と同時の 804・821）も中断される。
3. 中断した run は In Progress から再開されるため、結果を返し終えた作業が再実行される（817 は 11-30 03:29 に手動整理の直後に再着手）。
4. BOXP-457 の案（終了遷移の rev 更新、重複時の投影・移動・着手の保留）は実装済み。重複を収束させる手段と、終了遷移の失敗で runner を止めないことが欠けていた。

## 変更（runner `docker/codex-workspace/task-board/task_board_runner.bb`）

- D1: `move-card!` の重複・カード不在・不正 lane を `:board-conflict` 例外にする（プロセスを終了しない）。
- D2: 終了遷移が D1 で失敗し、担当が結果を返していたら、カード・票は変えず run を `:transition-pending` と記録、Notes に1回書く。結果が continue なら保留しない（1枚に戻れば続行）。
- D3: 最新 run が `:transition-pending`、または `:interrupted` で結果 done/blocked を返していた票は、In Progress から着手しない（Ready の再依頼は通常どおり）。保留一覧は保留が生まれた時点（`mark-run!`）で記録し、起動ごとに1回全票から補う。解除は重複も含めた票の全カードを見て「1枚以上あり In Progress が無い」とき（カード0枚では解除しない）。
- D4: 同じ票の重複カードが 60 秒同じ内容（レーンとカード行の組）のまま続き、票 frontmatter で一意に決まるとき（K1: 票の lane と rev に一致する1種類 / K2: 全行が同一）だけ1枚に収束。rev の無い旧カード・票より新しい rev のカード・票の無いカードは触らない。

## 検証

- `tests/codex-workspace/task-board-duplicate-cards-test.bb`: 判定表（仕様の例1〜6）、収束の待ち時間、D1 の例外、D3 の判定、深さ4の全順序列挙（merge・helper 更新・tick・再起動・Owner の Done）で「カード0枚にならない／新しい rev のカードを消さない／In Progress から再着手しない」。
- `tests/codex-workspace/task-board-runner-test.sh` の `test_duplicate_at_terminal_transition_is_not_rerun`: 実 runner の tick で、担当の実行中に重複行を足し、runner が exit 0、run が `:transition-pending`、手動で1枚にした後も再着手しないこと。変更前の runner では `runner exited with 1` で失敗することを確認。
- Lean / TLA+: 使わない（仕様 note に理由）。Obsidian Sync の merge と実際の並行性はモデル・テストの外。

## 配備後の確認

- runner ログに `converged duplicate board cards for BOXP-817`、817 が Done 1枚・票と rev 一致（既存の rev 修復 300 秒後）。
- BOXP-459 は TD-01 で整理済み（2026-11-30 の日次 run 開始済み）。保留ログが出ないこと。BOXP-210/211/408（rev なし）は変わらない。
