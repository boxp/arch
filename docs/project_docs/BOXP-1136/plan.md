# BOXP-1136: Archive 済み完了票の作業領域を Done 票と同じ基準で定期回収する

## 背景

- 本人決定（2026-12-08、家経由）: 「Archive されたチケットは完了扱いと同様に扱って良い。そこで起きうるリスクは許容する」。
- BOXP-1132 の設計案 P2（Archive だけ保護を厚くする）は採らない。
- 今の runner は盤内 `## Archive` のカードを「未完了」と読み、未完了票の回収（最新 2 run の保護・checkout の外のファイルで保留）だけを当てていた。

## 仕様

現行仕様 `Projects/codex-workspace-cleanup/spec.md` §6（Obsidian vault）に追記した。要点:

1. `## Archive` の `- [x] … status::done` カードを Done のカードと同じに読む（`prune-ticket-status`・`generated-ticket-hold`）。
2. 回収の流れ・検査は Done と同じ（最新 run も対象、checkout の外のファイルごと削除、salvage、lock・削除直前の読み直し）。
3. Archive から完了扱いになった票の run だけ、共有の親（run の外の worktree が登録された clone）と参照先（標準の場所の別 run の clone の alternates が指す）を残す。
4. `CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off` で元の読み方に戻せる（既定 on）。
5. Done・カードなし・保持日数・未完了票の回収・盤の退避・バックアップ/S3/Drive は変えない。

## Lean / TLA+

- Lean: 使わない。盤の行と票 → 完了扱いかの述語、run 内 clone の親子・参照の有無の判定で、順序で変わる規則がない。仕様の例を直接テストにした。
- TLA+: 使わない。回収の流れ・lock 番・削除直前の読み直しは Done と同じ物を使い、新しい書き込みや並行の段を足さない。

## 検証

- `test_prune_archive_done_cards`（仕様 §6 の表の例。実装前に失敗を確認）。
- 既存の prune / generated / dehydrate / salvage / stale 系 35 ケースと runner 内蔵テスト。
- 削除なしの対象確認: 本番の盤と作業領域を読み取りだけで照合（新しく完了扱いになる票・run の一覧）。

## 導入

1. PR のゲート（CI・codex review）を通してマージ。
2. runner への反映後、次の定期回収で Archive 票の run が消えること、非対象（未完了カード・再オープン・lock・共有の親）が残ること、runner が動き続けていることを確認する。
3. 問題があれば `CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off`。
