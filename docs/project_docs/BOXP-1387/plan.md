# BOXP-1387: 再開時の重複取得と制作中間物の蓄積を抑える

仕様: Obsidian `Projects/codex-workspace-cleanup/spec.md` §8。背景: `Projects/codex-workspace-storage/regrowth-review-BOXP-1385.md`。

## 原因

票専用 worktree（BOXP-1139）は、作った run の終わりに台帳へ登録される。runner ごと中断した run は登録に届かない。次の run からは「外来」に見え、案内文が run 内への clone を勧めていた。2026-12-22 に重複が出た 6 票はすべてこの形で、`arch` の `.git` を run ごとに 0.47〜0.59 GB 取り直していた。

## 変更（docker/codex-workspace/task-board）

1. 中断した run の登録の引き継ぎ（`runner/13-resume-storage.bb`）: 中断 run の開始記録に無く、作成時刻がその run の生存区間内にある worktree だけを、次の run の開始時に台帳へ登録する。証明できなければ今までどおり触らない。
2. clone の代わりに linked worktree: 票専用 worktree を使えないときの案内を、共有元の linked worktree を run 内に作るコマンドに変える。次の run は `repo` 欄に無いリポジトリでも引き継ぐ。前の run の作業領域の場所も案内する。
3. 再生成できる中間物の置き場: Pod のローカルディスクに票ごとの scratch を用意し、`CODEX_TASK_BOARD_SCRATCH_DIR` で渡す。種類別の場所（`cache`・`venv`・`arrays`・`frames`・`clones`）に入れた物だけを再生成可能と扱い、中身も確かめる。未使用・所有・再生成可能がそろえば 6 時間後に消す。不明な物が 1 つでもあれば丸ごと残す。

PVC の既存データの削除・移動、容量ガード、保持日数、配備の設定は変えない。

## テスト

`tests/codex-workspace/task-board-resume-storage-test.bb`（期待値は仕様 §8 の表）。実物の git と、開いているファイルの検査には実物のプロセスを使う。判定の条件を 1 つずつ壊した 12 個の変異をすべて検出した。

## Lean / TLA+

- Lean: 使わない。どちらも「記録と時刻 → する／しない」の述語で、順序で変わる規則が無い。
- TLA+: 使わない。台帳を書くのは票の lock を持つ run と、lock が無いときに guard の中で動く回収だけで、scratch の名前変更も同じ guard の中で行う（既存の `tla-lock-model` の範囲）。実際の並行実行は網羅していない。

## 戻し方

- `CODEX_TASK_BOARD_GHQ_ADOPT=off` で 1 を、`CODEX_TASK_BOARD_SCRATCH=off` で 3 を止める。全体は revert で戻る（台帳の形式は変えていない）。
