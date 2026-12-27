# BOXP-1441 家のノートで図・画像・動画・音声・Mermaid を見られるようにする

現行仕様は vault の `Projects/kohako-home/note-preview-spec.md`「図・動画・音声と vault 外の素材（BOXP-1441）」に記録する。

1. 原因は 3 つ別々。`<figure>` を文字のまま出す決まり、Mermaid を描く部品がないこと、`./media/` の実体が vault にないこと（検証素材は vault に置かない）。
2. 素材は vault の外の専用の置き場 `/home/boxp/kohako-note-media/` だけから読む。codex-workspace の読み取り口に `GET /media`（boxp/lolice）、家の BFF に本人限定の `POST notes/media` を足す。
3. 生の HTML は実行しない。決まった形にちょうど合う `<figure>` だけを家の部品として組み立てる。
4. Mermaid は同梱の部品を Web Worker の中だけで動かし、できた SVG は画像として置く。外部の描画サービスは使わない。
5. コメントの対象の番号と元の文の指紋は、文字で出していた時と同じにする。
6. Lean・TLA+ は使わない（入出力の関数で、順序で決まる規則がない）。仕様の表を直接テストにし、表示は実ブラウザーで確かめる。
7. 反映の順は lolice、arch のどちらが先でもよい（先に arch だけ反映されても、素材が見つからない理由が出るだけ）。反映後に PC・スマホ幅で実際の原稿を確かめる。
