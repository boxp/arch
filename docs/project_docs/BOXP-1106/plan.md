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
5. 重複起票が残るケースと入力検証の修正 (レビューの P2、本人選択②)
   - 差分を起票するのは **定期の回** (定期 run を読んだ tick、または予備の間隔の live 比較) だけ。手動 run と受入後の強制 live 比較は、確認と解消の記録だけで差分を起票しない。異常 (CI の失敗・欠測、live の失敗の報告) は回の外でも異常の項目だけで起票する。
   - 定期の回で live の収集が失敗したら、成功するか失敗が 3 回続くまで起票を保留し (`:round-pending`)、IaC と live (または live の異常) を 1 票にする。
   - 予備の比較は、未完了の定期 run が一覧に見えている間、最大 24 時間待つ。
   - 閾値の上書きは有限の正の 10 進数だけ。不正値は tick を変数名つきのエラーで止め、state を変えない。
   - 試験の子プロセスは閾値の上書きを親の環境から継承しない (`child-env`)。

## 溜まった日次分の整理

- 1 回 1 票・担当・順番 (一度に 1 票が公開と基準更新) の決まりは変えない。開いている票の担当は新しい週の票に入らないので、前回分が未完でも重複作業は積まれない。
- 溜まっていた未完了票 (BOXP-1097・BOXP-1105) は担当が重ならないので、統合や取消はせず各票で完了させる。照合結果と整理理由は BOXP-1106 の Notes に残す (両票の担当・順番・Notes・成果は変えない)。

## Lean / TLA+

使わない。変わるのは live を集める条件、起票する tick の条件 (定期の回と保留 1 ビット)、閾値で、担当と順番の状態機械は変えない。保留は「回が始まった / live が決着した」の 2 条件だけで、仕様の例の表を直接の試験で並べれば足りる。tick は lock で直列なので interleaving が無く、TLA+ の対象も無い。

## 確認

- `bb tests/codex-workspace/infra-diagram-refresh-test.bb` (新試験は修正前に失敗、修正後 75 件全通過。手動 run・強制比較で起票する前提だった既存 3 試験は、仕様の変更に合わせて期待を直した)
- マージ後: workflow の次回予定が 2026-12-13T18:17Z (日曜 UTC) であること、旧日次 run が 2026-12-07T18:17Z に起きないこと、codex-workspace image の refresh.bb が新版であること。
