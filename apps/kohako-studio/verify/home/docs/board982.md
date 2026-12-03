# board982.mjs（BOXP-982 段 1: 家の盤・閲覧のみ）

合成の盤（番号は BOXP-9xxxx だけ）を返す小さなサーバーで、ローカル build の家に盤を出す。実在の票・本番の盤・BFF は使わない。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
node apps/kohako-studio/verify/home/board982.mjs apps/kohako-studio/web/dist 8982
# http://127.0.0.1:8982/kohako/home.html#board           盤
# http://127.0.0.1:8982/kohako/home.html#board/BOXP-90013 票を開いた状態
# POST /__move で Ready の先頭を Blocked へ動かす（Obsidian 側の変更の代わり。15 秒以内に盤へ映る）
```
