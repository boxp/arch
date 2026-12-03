# BOXP-948: インフラ図の定期更新を 1 回 1 票で完結させる

## 背景

`refresh.bb` の `dispatch-signal` は、処理中の票 (`:active`) が開いている間、新しい差分をその票の Notes へ `append-note` で集約していた。
BOXP-745 が隔離ブラウザ (BOXP-905) 待ちで止まったため、11/27 以降の差分 9 回分が 745 へ追記され続け、新しい回が完結できなかった。

## 方針

現行仕様は vault の `Projects/infra-diagram-refresh/spec.md`。

1. 差分を項目 (`+事実` `-事実` `!異常の key`) の集合で扱い、開いている票ごとに担当 (`claims`) を `open/BOXP-N.edn` に持つ。
2. 回ごとに「今の差分 − 開いている票の担当」(U) を求め、U が空でなければ U だけで新しい票を作る。古い票へ追記しない。
3. key は U の sha256。同じ回の再試行は key で既存票を採用し、二重起票しない。
4. done になった票は担当を手放す。同じ key の票が 2 回閉じたら自動起票を止める (従来どおり)。
5. `accept` と新設の `iac-baseline` は、票の担当分だけを基準へ足し引きする。他の票の未反映分で基準を進めない。
6. 受入後の比較で担当が残っていないかを `status` の `accepted[].residual` で確かめてから done にする。
7. 旧 state の `:active` (BOXP-745) は、移行時の差分すべてを担当として `open/BOXP-745.edn` に移す。745 の Notes と PR #15814 は触らない。

## 維持するもの

- 差分なしでは agent を起動しない。canary、CI run の読み方、欠測と異常の判定、定期頻度、通知 (停止カード) は従来どおり。
- BOXP-905 の権限拡張はしない。

## 検証

- `tests/codex-workspace/infra-diagram-refresh-test.bb`: 仕様の例の表、再試行、閉じた票、担当分だけの accept と iac-baseline、residual、旧 state の移行、回・閉じる・受入を長さ 3 まで並べた列。
- 本番の state のコピーで移行を試し、745 が今の差分 247 項目をすべて担当し、未割当 0 になることを確認。
- 配備後: 本番 tick で `open/BOXP-745.edn` ができ、745 への追記が止まり、次の差分の回が別 ID の票になることを確認する。

## Lean / TLA+

使わない。決まりは集合の差と足し引きで直接テストに書ける。tick と accept は lock で直列。実際の並行は対象外。
