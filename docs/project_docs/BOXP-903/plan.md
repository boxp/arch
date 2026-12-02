# BOXP-903: Blocked を本人だけが解除できる票に限る

仕様: Obsidian `Projects/task-board-waiting-lane/spec.md` 14 章（B0 と行き先の改訂表）。

## 段階

1. 第1段（本PR）: flag `CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY`（既定 off）の裏で C5'（時刻なし external-hold → Waiting 24h）、T2（waiting の条件不備 → Waiting 1h）、N6 イベント `<票>-<run>-waiting`。
2. 第2段: T1（exit≠0・内部エラー → Waiting。利用枠拒否は reset まで待つ）。
3. 第3段: R4'/R9'（期限切れ・依存票消失 → Ready）。Lean WaitModel を先に改訂。R8 のエージェント担当票。
4. Hermes へ N6 の handoff → 反映確認 → flag を on → 本番の分類が runner・Board・通知で揃うことを確認。

## 守ること

- 本人が手で置いた Blocked・本人の保留は動かさない。owner-decision・new-scope・上限系は Blocked のまま。
- どの自動経路も連続上限（既定 5）で Blocked（wait-chain-limit）。
- TLA+ は使わない（新しい並行・再送なし）。
