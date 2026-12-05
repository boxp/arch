# embed1045.mjs（BOXP-1045: 票の欄とノートのプレビューの埋め込み画像）

BFF を `page.route` で完全にモックし、合成のノート（`Projects/kohako-home/verify/embed-1045.md`）・合成の票（BOXP-90002）と、スクリプトがその場で作る合成の PNG だけを返して、ローカル build の家を PC（1440×900）とスマホ（390×844・320×640）で確かめる。実在の票・ノート・画像・本番は使わず、vault に確認用画像を足さない。仕様は vault の `Projects/kohako-home/note-preview-spec.md`「埋め込み画像（BOXP-1045）」。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
# Playwright 1.56.1（mcr.microsoft.com/playwright:v1.56.1-noble など）で
node apps/kohako-studio/verify/home/embed1045.mjs <出力先（vault の外）>
```

- `![[名前.png]]` がノートのフォルダー → その `attachments/` の順に試されて出ること、`![](attachments/…%20….png)`・`![[…|120]]`（幅 120px）が出ること
- 参照切れは候補を全部試した後に理由を出し、本文の続きが読めること。対応外（`.svg`）は `添付: …` の文字、`![[ノート]]` はノートのリンク
- 外部画像（`https://`）と vault の外（`../` で根より上）は取りに行かないこと（外部通信 0）
- 票の欄で `![[Pasted image ….png]]` が `Tickets/attachments/` から出ること、参照切れ・外部画像でも節が読めること
- 画像が欄の幅を超えず、ページが横にはみ出さないこと

結果は `<出力先>/result.json`、画面は `<出力先>/{pc,phone,phone320}-{note,note-end,ticket}.png`。
