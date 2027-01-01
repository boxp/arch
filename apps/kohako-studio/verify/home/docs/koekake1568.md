# koekake1568.mjs（BOXP-1568）

頼まれた時刻の声かけの出方を、実ブラウザ（PC とスマホの幅）で確かめます。BFF はモックで、外への通信は遮断します。

- 使い方: `cd web && npx vite build --outDir <根>/kohako` の後、`SITE=<根> node koekake1568.mjs <出力先>`（playwright が要る）。
- 見るもの: 入力中は聞きに行かない、吹き出しと履歴に 1 回だけ出る、読み上げ、返事の送り方、出す直前の確認に通らなければ出さない。
- 仕様: vault の `Projects/kohako-home-koekake/spec.md` 決まり 11〜13・15。
