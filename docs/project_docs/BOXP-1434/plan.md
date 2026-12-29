# BOXP-1434: 読めない票だけを飛ばして知らせ、Runner の連続再起動を検知する

仕様の正本は vault `Projects/task-board-unreadable-ticket/spec.md`（U1〜U8、N1〜N4、R1〜R4）。

1. 票の読み書きの入口（`runner/01-board-lock.bb` の `readable-ticket-lines`）で、0 バイト・frontmatter なしを票単位の例外にする。process は終わらせない。
2. 各巡回（同期・待機・再確認・カード復元・候補選び・lock 回収・盤の archive）は、その票だけを飛ばす。票・カード・待機記録は変えない。
3. run の途中で読めなくなった票の結果は、既存の `transition-pending`（盤の重複と同じ保留）に入れ、再実行しない。
4. `runner/15-unreadable-tickets.bb` が票 ID と理由を `ai-ops/wait.prom` に出す。未完了の票が 6 件以上読めないときは新しい run を始めない。
5. 警報は boxp/lolice の `codex-task-board-unreadable-rules.yaml`（既存の Alertmanager → Hermes 経路）。

Lean・TLA+ は使わない（1 回の読みの成否で進むかを決めるだけで、状態も順序も足さない）。戻し方は、この変更の revert とイメージの再配備。
