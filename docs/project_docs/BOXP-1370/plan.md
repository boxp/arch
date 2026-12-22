# BOXP-1370 カードのない票の検出・一度だけの復元・起動までの追跡

仕様の正本: Obsidian `Projects/task-board-card-recovery/spec.md`（C1〜C12、例 E1〜E21）

## 原因

Hermes と codex-workspace が別々の vault で同じ盤ファイルを丸ごと書き、Obsidian Sync が後勝ちでそろえる。2026-12-11 の BOXP-1181 は 2ms 差の同時送信で起票直後のカードだけが消えた。runner の同期はカードを起点にするため、カードのない票はどこからも見えなかった。

## 変更

1. `runner/14-card-recovery.bb`: tick ごとに票とカードを照合する。カードが一度も届いていない rev は 1 回だけ復元し、run の開始を追う。一度見えたカードが消えた・条件が曖昧なら Blocked・`boxp` にして通知を 1 件出す。
2. `card-audit`: カードのない票と追跡中の復元の読み取り専用の一覧。週次の棚卸し（BOXP-368）が読む。
3. カードが 1 枚あり rev だけ古い場合（BOXP-409 の 12/22 の例）は既存の `sync-revision!` が直す。組み合わせを E17 で確かめる。

変えないもの: 待機（BOXP-1273）、静音（BOXP-409）、cron（BOXP-1228）、予算、承認、lock。

## 検証

- 隔離: `bb tests/codex-workspace/task-board-card-recovery-test.bb`（合成データのみ、agent は起動しない）。CI では runner テストの case `test_card_recovery` として動く（CI 定義は変えない）。
- 実稼働: 配備後に `task_board_runner.bb card-audit` で照合時刻が進むことと、誤った復元・停止がないことを見る。
- TLA+・Lean は不使用（理由は仕様の「検証の分担」）。Obsidian Sync 自体と 2 Pod の本当の同時書き込みは確かめていない。

## 切戻し

codex-workspace の環境に `CODEX_TASK_BOARD_CARD_RECOVERY=off` を入れる（`observe` なら判断を log に出すだけ）。またはこの PR を revert する。復元済みのカードと `card-recovery.edn` は残してよい。
