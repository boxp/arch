# BOXP-923: 完了票の回収で checkout 外のファイルを保護する

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（1 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923` §4。

## 背景

`prune-run-under-guard!` の `outside-checkout-hold` は未完了票の古い run（`:stale`）でしか動かず、完了票
（`:done`）では run 直下のメモや証跡が run ごと消えていた（BOXP-759 の 674・697）。本人が保護と有効化を承認（CD-03）。

## 変更

- `:done` でも `outside-checkout-hold` を見て、当たれば run を丸ごと残す。削除の直前にもう一度見る。
- 削除では run の元のパスをたどらない。1 回の rename で run を `<root>/prune-quarantine/` へ移し、そこで検査時の inode・
  入れ子の checkout・checkout 外のファイル・動作中のプロセスを確かめてから消す。違えば元の場所へ戻す。
  元のパスのどの階層を差し替えられても、消えるのは検査した run だけになる（レビューで 4 回続いた指摘の共通原因への対処）。
- rename の前から中で動いていたプロセスは `process-active` で残す。cwd を読めないプロセスは、完了票では従来どおり理由にしない。
- worktree の登録（`gitdir`）は書き換えない。登録が元の checkout を指し返すことを確かめ、git の worktree lock を付けてから動かす
  （途中で止まっても `git worktree prune` で失われない）。消した後は、検査して自分が lock を付けた登録だけを、元リポジトリの中で rename し、`gitdir`・中身（index など）が元のままで元のパスに何も無いことを見て消す（中断後の復元でも照合し、違えば戻す。
  登録が元リポジトリと別のファイルシステムにある run は残す）。
  元リポジトリの `git worktree prune`（他の worktree の登録も消しうる）は、run ごとにも回の最後にも実行しない。
- rename は `mv --no-copy`。別のファイルシステムなら失敗して run を残す（コピーしない）。相対パスの worktree も回収できる。
- 途中で止まった分は、次の回収の最初に元の場所へ戻す。元の場所が使われていれば重ねずに残す。
- 検査の後に checkout の中へ書かれたファイルは、この変更の対象外（従来どおり checkout ごと消える）。
- BOXP-209 の plan の該当文も直した。
- 設定・環境変数は足さない。戻すときはこの変更を revert する。
- checkout の中の無視ファイルの扱いは変えない。

Lean・TLA+ は使わない（入力 → 判定の述語で、削除の条件を狭めるだけ。新しい並行操作なし）。
