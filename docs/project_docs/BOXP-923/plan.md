# BOXP-923: 完了票の回収で checkout 外のファイルを保護する

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（1 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923` §4。

## 背景

`prune-run-under-guard!` の `outside-checkout-hold` は未完了票の古い run（`:stale`）でしか動かず、完了票
（`:done`）では run 直下のメモや証跡が run ごと消えていた（BOXP-759 の 674・697）。本人が保護と有効化を承認（CD-03）。

## 変更

- `:done` でも `outside-checkout-hold` を見て、当たれば run を丸ごと残す。削除の直前にもう一度見る。
- 実際の削除は checkout だけを木ごと消し、残りは `rmdir(2)` だけで消す（空でない・directory でなくなったものは消えない）。
  checkout は検査の前に取った inode（本体と `.git`）と照合し、別名に rename した後もう一度照合してから消す。
  独立 clone も、外のリポジトリの worktree も（`git worktree move` → 再照合 → `remove`）同じ手順に揃え、
  検査済みのパスを後から使う再帰削除を残さない。submodule を持つ worktree は `move` が拒むので残る。
  別の物に替わっていたら `checkout-replaced` で残す。
- BOXP-209 の plan の該当文も直した。
- 設定・環境変数は足さない。戻すときはこの変更を revert する。
- checkout の中の無視ファイルの扱いは変えない。

Lean・TLA+ は使わない（入力 → 判定の述語で、削除の条件を狭めるだけ。新しい並行操作なし）。
