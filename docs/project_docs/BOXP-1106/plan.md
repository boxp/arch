# BOXP-1106: lolice の構成図更新を週次に変更し、溜まった日次分を整理する

## 背景

インフラ図の定期更新 (BOXP-436 / BOXP-948) は、公開 IaC の比較 (GitHub Actions、毎日 03:17 JST) と、
codex-workspace の毎時 tick による live metadata の比較 (20 時間間隔) の 2 つが起点だった。
同じ変更を IaC と live で別の回に拾うため、日付ごとに票が溜まっていた
(未完了の票は vault 側で照合し、内容は公開リポジトリに書かない)。

## 変更

1. `schedule-infra-diagram-refresh.yml` の cron を `17 18 * * *` → `17 18 * * 0` (毎週月曜 03:17 JST)。時刻帯は維持。
2. `refresh.bb`
   - live は「定期 (`event=schedule`、canary 以外) の run を読んだ tick」で集める。IaC と live の差分が同じ回 = 1 票になる。
   - 定期 run が来ない週の予備: 前回の live 試行から 192 時間。
   - CI 欠測 (`!ci-stale`) は 36 → 204 時間 (7 日 + 36 時間)。
   - 失敗の再試行、受入後の live 確認 (間隔を待たない) は従来どおり。手動 run (`workflow_dispatch`) では live を集めない。
   - 閾値は env (`INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS` / `INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS`) で上書き可。既存の試験は日次の値で動かし、週次の既定値は `weekly-*` 試験で確かめる。
3. README の頻度・欠測の記述を更新。
4. 現行仕様 (vault `Projects/infra-diagram-refresh/spec.md`) に「頻度: 週 1 回 (BOXP-1106)」の決まりと例の表を追加 (先行)。

## 溜まった日次分の整理

- 1 回 1 票・担当・順番 (一度に 1 票が公開と基準更新) の決まりは変えない。開いている票の担当は新しい週の票に入らないので、前回分が未完でも重複作業は積まれない。
- 溜まっていた未完了票 (BOXP-1097・BOXP-1105) は担当が重ならないので、統合や取消はせず各票で完了させる。照合結果と整理理由は vault の各票 Notes に残す。

## Lean / TLA+

使わない。変わるのは live を集める条件と閾値だけで、状態機械と担当の決まりは変えない。tick は lock で直列。

## 確認

- `bb tests/codex-workspace/infra-diagram-refresh-test.bb` (新試験は修正前に失敗、修正後 69 件全通過)
- マージ後: workflow の次回予定が 2026-12-13T18:17Z (日曜 UTC) であること、旧日次 run が 2026-12-07T18:17Z に起きないこと、codex-workspace image の refresh.bb が新版であること。
