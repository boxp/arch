# BOXP-923: 完了票の回収で checkout 外のファイルを保護する

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（1 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923` §4。

## 背景

`prune-run-under-guard!` の `outside-checkout-hold` は未完了票の古い run（`:stale`）でしか動かず、完了票
（`:done`）では run 直下のメモや証跡が run ごと消えていた（BOXP-759 の 674・697）。本人が保護と有効化を承認（CD-03）。

## 方針（本人選択①、CD-07 で縮小）

checkout の外にファイルがある完了 run は、隔離も部分削除もせず丸ごと残す。それ以外の削除手順は main のまま
（`git worktree remove` → `fs/delete-tree`）。以前この PR に入れていた隔離（`prune-quarantine`）・確定の印・
続きの削除・worktree lock・ブランチ回収の後回しは全部外した（レビューで削除・復元経路の指摘が続いたため。BOXP-928/945）。

## 変更

- `:done` でも `outside-checkout-hold` を見て、当たれば run を丸ごと残す（`outside-checkout path=…`）。
- 完了 run の中で動くプロセス・マウントがあれば同じく残す（`process-active` / `mount-present`）。cwd を読めない
  プロセスは、完了票では従来どおり理由にしない。`--dry-run` も実行時と同じ理由で残すと報告する。
- 削除の直前（計測と票の再確認の後）にもう一度同じ検査をする。
- run 自体が checkout なら外は無いので外の検査はしない（従来どおり checkout の検査で決まる）。
- 例: 完了票の run に `notes.txt` / `deploy-evidence/shots/a.png` / 壊れた symlink → 残す。checkout だけの run → 従来どおり消える。
  run 自体が clean な clone/worktree → 消える。run 自体の clone に未追跡ファイル → `uncommitted-changes` で残る。

## 限界（main と同じ）

- 最後の検査から `fs/delete-tree` までの間に書かれたファイル、検査後に checkout の中へ書かれたファイルは消えうる。
  このPRは削除の条件を狭めるだけで、削除の仕組み自体は変えない。
- 保護で残る量が増える（実測の最大見積り約4.8GB/日）。空きが20GBを切る前に本人へ報告する（CD-04）。

## 検証

- `test_prune_workspaces` に BOXP-316〜318（外のファイル・ディレクトリ・symlink）、351〜353（run 自体が checkout）、
  354（完了 run の中のプロセス、dry-run と実行の両方）を追加。main の runner では失敗、この変更で成功。

Lean・TLA+ は使わない（入力 → 判定の述語で、削除の条件を狭めるだけ。新しい並行操作・状態遷移を足さない）。
設定・環境変数は足さない。戻すときはこの変更を revert する。
