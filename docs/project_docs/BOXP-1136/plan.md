# BOXP-1136: Archive 済み完了票の作業領域を Done 票と同じ基準で定期回収する

## 背景

- 本人決定（票 BOXP-1136 の Summary と Conditions を参照）により、盤内 Archive の完了票を作業領域の回収で Done 票と同じに扱う。
- BOXP-1132 の設計案 P2（Archive だけ保護を厚くする）は採らない。
- 今の runner は盤内 `## Archive` のカードを「未完了」と読み、未完了票の回収（最新 2 run の保護・checkout の外のファイルで保留）だけを当てていた。

## 仕様

現行仕様 `Projects/codex-workspace-cleanup/spec.md` §6（Obsidian vault）。要点:

1. `## Archive` の `- [x] … status::done` カードを Done のカードと同じに読む（`prune-ticket-status`・`generated-ticket-hold`）。
2. 回収の流れ・検査は Done と同じ（最新 run も対象、salvage、lock・削除直前の読み直し）。
3. Archive にカードがある票の run だけ、次を残す: 稼働中（マウント、プロセスの cwd・root・開いているファイル・起動引数）、run の中に自前の Git ディレクトリがある（`archive-own-git-dir`、形で判定し別 run は走査しない）、検査失敗。`git worktree remove` の後に票をもう一度読み、完了扱いでなくなっていたら残す。
4. `CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off` で元の読み方に戻せる（既定 on）。
5. Done・カードなし・保持日数・未完了票の回収・盤の退避・バックアップ/S3/Drive は変えない。

## Lean / TLA+

- Lean: 使わない。盤の行と票 → 完了扱いかの述語と、run の中の形の判定で、順序で変わる規則がない。仕様の例を直接テストにした。
- TLA+: 使わない。回収の流れ・lock 番・削除直前の読み直しは Done と同じ物を使う。足した読み直し（worktree remove の後）は 1 回の追加の読み直しで、新しい並行の段は足さない。

## 検証

- `test_prune_archive_done_cards`（仕様 §6 の表の例。修正前の実装で失敗を確認）。
- 既存の prune / generated / dehydrate / salvage / stale / workspace 系と runner 内蔵テスト。
- 削除なしの対象確認: 本番の盤と作業領域を読み取りだけで照合。

## 導入

1. 本人経路の【承認】（残る限界の許容）が Conditions に登録されてから、PR のゲート（CI・codex review）を通してマージ。
2. 反映（image 配備）の直前に BOXP-1131 が Done であることを確かめ、結果を票の Notes に記録する（CD-01）。
3. runner への反映後、次の定期回収で Archive 票の run が消えること、非対象が残ること、runner が動き続けていることを確認する。
4. 問題があれば `CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off`。
