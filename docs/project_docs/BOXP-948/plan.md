# BOXP-948: インフラ図の定期更新を 1 回 1 票で完結させる

## 背景

`refresh.bb` の `dispatch-signal` は、処理中の票 (`:active`) が開いている間、新しい差分をその票の Notes へ `append-note` で集約していた。
BOXP-745 が隔離ブラウザ (BOXP-905) 待ちで止まったため、11/27 以降の差分 9 回分が 745 へ追記され続け、新しい回が完結できなかった。

## 方針 (停滞レビュー BOXP-953 を受けた作り直し)

現行仕様は vault の `Projects/infra-diagram-refresh/spec.md`。

最初の実装は、票の写し (`open/BOXP-N.edn`、`pending.edn`、state の起票回数と受入履歴、`publish.lock`) を足すたびに「写しの書き込みの間で止まる」P1 が出続けた (7→5→5→3→5 件)。BOXP-953 の推奨 (案 C) に従い、写しを捨てて票の Markdown から導く形に作り直した。

1. 差分を項目 (`+事実` `-事実` `!異常の key`) の集合で扱う。回ごとに「今の差分 − 担当を持つ票の担当」(U) を求め、U が空でなければ U だけで新しい票を作る。古い票へ追記しない。
2. 担当は `claims/<key>.edn` (key = U の sha256) に**起票の前**に書き、票の本文の key から引く。起票の後に止まっても票と担当が両方あるので二重に起票しない。state には票の写しを持たない。
3. 受入は `accepted/BOXP-N.edn`、受入後の成功した比較の結果は `verified/BOXP-N-{ci,live}.edn` に書き、より新しい比較で書き換える (前の結果は `:history`)。受入した票は done になっても確認の記録ができるまで担当を持つ。
4. 起票の上限は vault の同じ key の票から数える (最後に解消した票より後の done の票が 2 枚で停止)。停止通知は vault で探してから作る。
5. `accept` と `iac-baseline` は票の担当分だけを基準へ足し引きする。accept は「基準 → 受入の記録 → 候補の削除」で、再実行で完了する。state の比較結果・異常・live 連続失敗数は変えない。
6. lock を取れない accept / mark-published は終了コード 1 で失敗する (main にあった挙動の修正、BOXP-953 の PR-A 相当)。
7. 旧 state の `:active` は移行時の差分すべてを `claims/legacy-BOXP-N.edn` に書いて担当にする。

## PR の分け方

- BOXP-953 は PR-A (main にあった 3 件) / PR-B (1 回 1 票) / PR-C (票をまたぐ配備の直列化) を勧めた。PR-A の 3 件は PR-B で書き換える accept と停止通知そのものなので、同じ PR で直した (別 PR にすると同じ行を 2 回変える)。
- PR-C (票をまたぐ配備の直列化) は当初別 PR の予定だったが、照合を足す方式で同じ種類の P1 が 3 回続いたため (BOXP-588 の同一ファイル連続指摘)、ロックファイルの受け渡しを持たない形 (OS のファイルロックを取ったまま deploy から promote までを 1 プロセスで行う) にしてこの PR に入れた。

## 維持するもの

- 差分なしでは agent を起動しない。canary、CI run の読み方、欠測と異常の判定、定期頻度、通知 (停止カード) は従来どおり。
- BOXP-745 の Notes・PR #15814・検証証跡は変更しない。BOXP-905 の権限拡張はしない。

## 検証

- `tests/codex-workspace/infra-diagram-refresh-test.bb`: 仕様の例の表、再試行、閉じた票、担当分だけの accept と iac-baseline、residual、旧 state の移行、lock 中の accept、live 連続失敗数。
- 停止点の全列挙 (`every-stop-point-converges`): 仕様の例を live と IaC で 1 本にした 14 手の列の各手 × 各停止点 (tick: 担当ファイル後・起票後・通知後・state 保存前、accept: 基準後・記録後) で止めて止めずにやり直し、結果が仕様の期待値 (票 4 枚、通知 1 枚、票ごとの担当、live 基準、T1 の residual) と同じになること、I1 (担当が重ならない) と I4 (未割当が残らない) を確かめる。作り直しの途中で、確認を記録した tick が state 保存前に止まると古い live の比較結果が残る問題をこの試験が捕まえた。

## Lean / TLA+

使わない。tick と accept は lock で直列なので interleaving を持たず、問題は「どの書き込みの後で止まるか」で、実装に停止点を置いて全部並べれば有限。実際の並行と lock の外の操作は対象外。票をまたぐ配備は 1 つの mutex (OS のファイルロック、プロセス終了で解放) の中で照合から promote までを行うので、ロックの受け渡しの手順が無く TLA+ の対象が残らない。

## 本人選択①: 公開と基準更新の直列化 (CD-02)

9 回目の codex review の P1 (cache ごとの publish.lock、`:promoting` 残存時のデータだけの更新、ロック外の基準 PR によるサムネイル巻き戻り、CI 比較結果の票間共有、accept の再試行) は「複数票が同時に公開・基準更新を行う」ことが共通の原因だった。本人選択① (Notes CD-02) に従い設計を縮小した。

- 順番 = 担当を持つ票のうち番号が最も小さい票。`stage` `deploy` `promote` `live-candidate` `iac-baseline` `accept` は順番の票だけが行う (`require-turn`)。先行票が done になり受入後の確認が済むまで次の票は待つ。起票は待たない (別 ID)。
- 順番の間は他票が基準を変えないので、accept の `:applied` 回避を外し、候補を作り直して受け入れ直せる形にした (#777)。
- `publish.lock` は vault ごとにホストの一時領域で取る (#214)。順番が票をまたぐ公開を止め、ロックは同じ票の deploy/promote の重なりを止める。
- 個別の欠落: live-candidate に定期比較と同じ収集異常の検査 (#827)。CI の比較結果を成功した比較のうち最も新しい run にする (#169)。
- PR #16044 の履歴と消費済みの gate 枠は保持し、PR を作り直さない (TD-01)。
