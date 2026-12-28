# media1441.mjs（BOXP-1441: ノートの図・動画・音声と Mermaid）

BFF を `page.route` でモックし、合成のノートをローカル build の家で PC（1440×900）とスマホ（390×844）に出して確かめる。仕様は vault の `Projects/kohako-home/note-preview-spec.md`「図・動画・音声と vault 外の素材（BOXP-1441）」。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
# Playwright 1.56.1（mcr.microsoft.com/playwright:v1.56.1-noble など）で
node apps/kohako-studio/verify/home/media1441.mjs <出力先（vault の外）>
```

- 画像・動画・音声・図の数、出せない物の理由、決まりから外れた `<figure>` が文字のままなこと
- 図の中の外部画像を含めて外部通信がないこと、素材のパスが URL に出ないこと
- コメントの対象の数が本文のまとまりの数と同じこと、横にはみ出さないこと、`図を大きく`・`元の文を見る`・閉じる

`NOTE_FILE`（原稿）・`NOTE_PATH`（vault 相対パス）・`READER`（読み取り口の URL）を渡すと、実際の原稿と素材で同じ数を確かめる。画面には原稿が写るので、出力先を公開しない。
