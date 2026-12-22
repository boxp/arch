# BOXP-1245: 定期起票の既存票判定を決まった場所に限定する

## 問題

`recurring_events.bb` は Tickets と Task Board の全文から occurrence-key を部分一致で探して「既存票あり」と判定していた。調査メモに key を書くだけで `needs-human-check` になり、Codex Cron `recurring-events-apply` の手順によりその日の apply 全体が見送られた (12/7 の dry-run と 12/14 の通常実行)。

## 方針 (現行仕様: vault `Projects/recurring-events/spec.md` 決まり 5・6)

1. 既存票とみなすのは、票の `- occurrence-key: <key>` 行 (行全体の完全一致) と、カードのリンクより後ろの `occurrence::<key>` トークンだけにする。dry-run と lock 内の再確認で同じ関数を使う。
2. 生成する票は必ず上の行を持つ。以前は Ticket Template に「元イベントファイル」の文字があるとメタデータを省いていたため、判定を狭めるだけだと、票だけ書けて state の記録に失敗した場合に二重起票しうる。

state.edn と既存票は書き換えない。

## 検証

- `tests/codex-workspace/recurring-events-test.sh`: 仕様の例の表を直接確かめる。修正前は 6 件が失敗した。
- 期待値の変更: 既存 fixture の `occurrence-key: …` (先頭の `- ` なし) は生成票の形ではないため、`- occurrence-key: …` に直した。
- Lean / TLA+ は使わない: 順序に依存しない入出力の判定で、排他の仕組みは変えないため。
- 配備後: Pod 内の版が一致することと、本番 vault の dry-run で要確認 0 件を確認する。

## 戻し方

この PR を revert して配備し直す。state の形式は変えないため、データの戻しは不要。
