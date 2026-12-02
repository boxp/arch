# dolls912.mjs（BOXP-912）

家の人形を、作業中（In Progress）と休憩姿（Waiting）が混ざった状態で PC（1440x900）とスマホ縦（390x844）に開き、次を確かめて `<出力dir>/result.json` と画面写しに残します（仕様 `Projects/kohako-home/model-dolls-home-spec.md` 8 章）。

- 並び: 作業中の人形が先、休憩姿の人形が後（`data-pose`）。休憩姿は名前の札に「休憩」の印、件数の数字は Waiting の票だけ。PC 5 体・スマホ 3 体＋「+N」は両方を合わせて数える
- 絵: 作業中は `-v2.<8桁>.webp`、休憩姿は `-rest1.<8桁>.webp` が読めたか
- 休憩姿の人形を押した時のカード: 「休憩中・自動再開待ち…」の状態行、票の札、Obsidian リンク、Esc で閉じる
- 「+N」の一覧が「作業中の人形」「休憩中の人形（自動再開待ち）」の 2 つの見出しに分かれること
- 重なり・画面の外・ページのエラー・外への通信・4xx/5xx

```
PW_WS=ws://127.0.0.1:<port>/ node dolls912.mjs out/local ../../web/dist          # 手元 build・API は見本
PW_WS=ws://127.0.0.1:<port>/ BASE=http://<Service>/kohako/home.html TOKEN_FILE=<token> node dolls912.mjs out/deployed   # 配備版
```

配備版の並びは、その時のボードの In Progress・Waiting の票で決まります（見本ではありません）。
