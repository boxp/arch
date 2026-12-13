# ticket1025.mjs（BOXP-1025: 票の欄の読みやすさを前後で比べる）

BFF を `page.route` で完全にモックし、合成の盤と票（番号は BOXP-9xxxx だけ）を bff の解析器（`bff/dist/kanban.js`）で返して、ローカル build の家を PC（1440×900）とスマホ（390×844）で測る。実在の票・本番の盤は使わない。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
# Playwright 1.56.1（mcr.microsoft.com/playwright:v1.56.1-noble など）で
DIST=<測る web/dist> node apps/kohako-studio/verify/home/ticket1025.mjs <出力先（vault の外）>
```

- 測る値: 欄の幅・本文の幅・本文の字と行間・合成の段落の 1 行の字数・題名の字・本文の始まる位置と見える高さ・盤の頭と列が見えているか・項目（列・優先度・担当・repo）の高さ
- 退行の確認: 題名・優先度・節の `編集`・メモの入口があり、節の `編集` で入力欄が開く／`Obsidianで開く` の行き先／本文の票リンクで進んで `‹ BOXP-90001 へ戻る` で戻る／`×` で票の欄だけ閉じ、盤の頭と列が戻る
- PC とスマホで「広げる」を押すと列が隠れ、本文が広がる。書きかけの入力欄が残り、再読み込みしても広いまま。「元に戻す」で通常幅に戻る。
- main の build を `DIST` に渡すと「前」を測れる（`広げる` は「無し」と記録）

結果は `<出力先>/result.json`、画面は `<出力先>/{pc,phone}-*.png`。
