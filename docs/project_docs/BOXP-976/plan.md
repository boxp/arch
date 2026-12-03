# BOXP-976: 古い完了カードを盤の外へ自動退避し Task Board を軽くする

仕様: vault `Projects/task-board-archive/spec.md`（spec_feature: task-board-archive）

## 現状（2026-12-03 実測）

- `Boards/Task Board.md` 211,727 B / 1,031 行。`## Archive` に 912 カード（完了 909、`status::blocked` 2 = BOXP-654/659、旧形式リンク 1 = BOXP-58）。
- Done → Archive への移動はコード上の書き手が無く、Obsidian Kanban の手動アーカイブ。Archive は runner・helper・vault_writer・events のどれもレーンと見ていない。

## 方針

1. `board_archive.bb`（判定・描画だけの純関数 + 読み取り専用 `plan` CLI）。
2. runner の loop に `maybe-archive-board!`（UTC 1 日 1 回、`CODEX_TASK_BOARD_ARCHIVE=off` で停止、保持日数 `CODEX_TASK_BOARD_ARCHIVE_RETAIN_DAYS` 既定 14）。書き手は runner だけ。通知なし。
3. 退避先 `Boards/Task Board Archive/YYYY-MM.md` へ先に追記・読み直し → 盤が計画時と同じときだけ盤から削除（中断・重なりでも消失・重複なし）。
4. 依存待ち（TASK_BOARD_WAIT_FOR）は「盤にカード無し + 票 done + 退避先に同 rev の完了行」を Done とみなす。
5. 再オープンは既存 helper `update --lane Ready`（カードを作り直す）。

## 試行（実盤への plan、書き込みなし、today=2026-12-03 / 14 日）

- 退避 586 枚（2026-05:10, 06:2, 07:95, 08:23, 09:22, 10:136, 11:298）、保持 324 枚。
- 211,727 B → 86,141 B、1,031 行 → 446 行。
- 報告のみ（動かさない）: Archive の BOXP-654/659（blocked）、旧形式 BOXP-58（backlog）、旧形式の完了 1 件。

## 形式手法

- Lean: 不要（1 枚ごとの入力→出力の判定。テストで直接確認）。
- TLA+: 不要（共有ロックの無い既存書き手との並行は変えず、読み直しで避けるだけ。中断・重なりは停止点テストで確認。実際の並行は未検証）。

## 戻し方

- 停止: `CODEX_TASK_BOARD_ARCHIVE=off`、または PR revert。
- 盤へ戻す: `YYYY-MM.md` のカード行を盤の `## Archive` 末尾へ貼り戻す。

## 未確認

- Obsidian 実機（Kanban）での開き具合。
