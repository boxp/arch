# incident1043.mjs（BOXP-1043: 家の Incident Board を実ブラウザーで確かめる）

BFF を `page.route` で完全にモックし、障害は bff の合成（`bff/dist/incidents.js` の `syntheticIncidents`、番号は INC-90xx だけ）、盤と票は合成（BOXP-9xxxx）を返して、ローカル build の家を PC（1440×900）とスマホ（390×844）で確かめる。実在の障害・本番は使わない。期待値は vault `Projects/kohako-home/incident-board-spec.md`。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
# Playwright 1.56.1（mcr.microsoft.com/playwright:v1.56.1-noble など）で
DIST=<web/dist> node apps/kohako-studio/verify/home/incident1043.mjs <出力先（vault の外）>
```

- 入口: `盤` は Task Board から開く／切替の字（PC `Task Board`・`Incident Board 1`、スマホ `Task`・`Incident 1`）／切替は履歴を積まない
- 一覧: 対応中 → Follow-up → Resolved の順、Resolved は 2 件＋`さらに 1 件表示`、Follow-up の行に影響の解消と再発防止、書く部品が無く `閲覧のみ`
- 詳細: Current Status の枠と主な時刻、節の一覧（Notes に件数）、PC は広い詳細（本文 700px まで）、チェックボックスは押せない、節へ飛ぶ
- 戻り方: PC は行から開いても積まない（`‹` なし、`×` で一覧。通知の盤リンクから開いた一覧の行でも `×` は一覧へ、盤の `×` で受信箱へ戻り盤の開いた状態が残らない）、スマホは積んで `‹ 一覧へ戻る`／本文の票へ進むと `‹ INC-9003 へ戻る`、票の本文の `INC-9003` から戻る操作・`‹` で同じ送り位置に戻る／通知の `INC-9003` から開いて `‹ 受信箱へ戻る`、`×` で受信箱（書きかけが残り、盤の入口は閉じた状態）／直接開く（再読み込み）と `‹` なし、Esc で一覧／見つからない障害
- 使えない時（`incidents_disabled`）: 切替を出さず、障害のリンクはノートのプレビュー（`#note/…`）
- 外部への通信と、障害の口への GET 以外の要求が 0 件であること

結果は `<出力先>/result.json`、画面は `<出力先>/{pc,phone}-*.png`。
