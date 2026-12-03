# BOXP-923: 完了票の回収で checkout 外のファイルを保護する

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（1 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923` §4。

## 背景

`prune-run-under-guard!` の `outside-checkout-hold` は未完了票の古い run（`:stale`）でしか動かず、完了票
（`:done`）では run 直下のメモや証跡が run ごと消えていた（BOXP-759 の 674・697）。本人が保護と有効化を承認（CD-03）。

## 変更

- `:done` でも `outside-checkout-hold` を見て、当たれば run を丸ごと残す。削除の直前にもう一度見る。run 自体が checkout なら外は無いので見ない（従来どおり checkout の検査で決まる）。
- 削除では run の元のパスをたどらない。1 回の rename で run を `<root>/prune-quarantine/` へ移し、そこで検査時の inode・
  入れ子の checkout・checkout 外のファイル・動作中のプロセスを確かめてから消す。違えば元の場所へ戻す。
  元のパスのどの階層を差し替えられても、消えるのは検査した run だけになる（レビューで 4 回続いた指摘の共通原因への対処）。
- rename の前から中で動いていたプロセスは `process-active` で残す。cwd を読めないプロセスは、完了票では従来どおり理由にしない。
  完了票の判定の時点でも同じ検査をし、`--dry-run` も実行時と同じく `process-active` / `mount-present` で残すと報告する。
- 消す順は checkout 以外の空ディレクトリが先、checkout が後。空ディレクトリを全部消せなければ（書き込み不可の親など）
  `delete-failed` で、checkout を1つも消さずに run ごと戻す。戻すときは、checkout と一緒に消えた親ディレクトリを
  消す前に記録したモードで作り直す（記録が無ければ 0700。既定の 0755 で作ると中のファイルが他人に見えるため）。
- checkout は1つずつ消すので、1つ目を消す前に全部の checkout の中のディレクトリが読み・書き・検索できることを確かめ、
  できなければ `delete-failed undeletable` で何も消さずに戻す（空ディレクトリを消すより前）。その後の I/O エラーで一部だけ消えたときは、
  理由に `deleted=` で消えた checkout、`partial=` で途中まで消えた checkout を書く（限界として残る）。
- worktree の登録は書き換えも移動も削除もしない。登録が元の checkout を指し返すことを確かめ、git の worktree lock を付けてから動かす
  （途中で止まっても `git worktree prune` で失われない）。lock は理由を書き終えたファイルの hard link で置き、空の lock を残さない。消した後は自分の lock だけを外し、登録を消すかどうかは従来どおり回の最後の
  `git worktree prune` で git が決める（BOXP-928 のレビューの案 B'。登録を自前で消すと「見てから消すまで」の隙間がなくならない）。
  登録がある間は `git branch -D` できないので、ブランチの回収は prune の後に移した。
- 限界（従来と同じ）: 元のパスに無い worktree の登録は、回の最後の prune で消えうる。回の途中で止まると、登録とブランチが残る。
- rename は `mv --no-copy`。別のファイルシステムなら失敗して run を残す（コピーしない）。相対パスの worktree も回収できる。
- 途中で止まった分は、次の回収の最初に元の場所へ戻す（戻し先は絶対パスで記録し、次の回の作業ディレクトリに左右されない）。元の場所が使われていれば重ねずに残す。
- 検査の後に checkout の中へ書かれたファイルは、この変更の対象外（従来どおり checkout ごと消える）。
- BOXP-209 の plan の該当文も直した。
- 設定・環境変数は足さない。戻すときはこの変更を revert する。
- checkout の中の無視ファイルの扱いは変えない。

Lean・TLA+ は使わない（入力 → 判定の述語で、削除の条件を狭めるだけ。新しい並行操作なし）。
