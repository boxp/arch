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
- 確定の線（BOXP-945 のレビュー推奨）: 検査が全部通ったら置き場の箱に「確定」の印を書く。印の前は何も消さず作らず、
  当たれば rename だけで checkout と run を戻す（親ディレクトリは一度も消えないので inode・モード・グループ・setgid・ACL は元のまま）。
  票のディレクトリが無くなっていたら作らずに箱に残す（`quarantine-kept`）。消せるかの事前確認（全 checkout と run の残りのディレクトリが
  読み・書き・検索できる）も印の前で行い、当たれば `delete-failed undeletable` で丸ごと戻す。
- 印の後は元の場所へ何も戻さない。空ディレクトリを `rmdir`、続けて checkout を消す。途中で失敗したら残りを箱に置いたまま
  `delete-incomplete path=<箱> ... deleted=... partial=...` のエラーにし、次の回の最初に続きを消す。続きを消し終えたら、
  箱に記録した元リポジトリとブランチを、その回の `git worktree prune` とブランチ回収に加える。印の後に run の残りへファイルが
  書かれていたら、checkout を1つも消さずに箱ごと残す。以前の「消す前にモードを記録し、戻すとき作り直す」処理は外した。
- worktree の登録は書き換えも移動も削除もしない。登録が元の checkout を指し返すことを確かめ、git の worktree lock を付けてから動かす
  （途中で止まっても `git worktree prune` で失われない）。lock は理由を書き終えたファイルの hard link で置き、空の lock を残さない。消した後は自分の lock だけを外し、登録を消すかどうかは従来どおり回の最後の
  `git worktree prune` で git が決める（BOXP-928 のレビューの案 B'。登録を自前で消すと「見てから消すまで」の隙間がなくならない）。
  登録がある間は `git branch -D` できないので、ブランチの回収は prune の後に移した。
- 限界（従来と同じ）: 元のパスに無い worktree の登録は、回の最後の prune で消えうる。回の途中で止まると、登録とブランチが残る。
- rename は `mv --no-copy`。別のファイルシステムなら失敗して run を残す（コピーしない）。相対パスの worktree も回収できる。
- 印の前で止まった分は、次の回収の最初に元の場所へ戻す（戻し先は絶対パスで記録し、次の回の作業ディレクトリに左右されない）。元の場所が使われていれば重ねずに残す。
- 検査の後に checkout の中へ書かれたファイルは、この変更の対象外（従来どおり checkout ごと消える）。
- BOXP-209 の plan の該当文も直した。
- 設定・環境変数は足さない。戻すときはこの変更を revert する。
- checkout の中の無視ファイルの扱いは変えない。

Lean・TLA+ は使わない（入力 → 判定の述語で、削除の条件を狭めるだけ。新しい並行操作なし。確定の線は「移した → 確定 → 消した」の一方向で、守る規則は「印の前は消さない・作らない」「印の後は元の場所へ置かない」の2つ。置き場は排他で並行する相手がなく、各段での中断を1つずつ並べるテストで足りる）。
