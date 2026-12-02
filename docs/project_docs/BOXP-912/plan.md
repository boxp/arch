# BOXP-912: kohako-home に休憩姿の Waiting 人形を表示する

仕様: Obsidian `Projects/kohako-home/model-dolls-home-spec.md` 8 章（W1〜W8）。

1. 投影（lolice `kohako_board.py`）の上限を 30→60 件にし、Waiting まで載るようにする（boxp/lolice#1615、並び順は不変）。
2. BFF: Waiting の票を `tasks.restingDolls` / `tasks.waiting` として作業中とは別に返す。`/status/tickets/<id>` は In Progress と Waiting を `lane` 付きで返し、Blocked 等は 404。本人限定は不変。
3. web: 作業中→休憩姿の順で合わせて PC 5 体・スマホ 3 体、休憩姿は「休憩」の印・別色の札、カードに「休憩中・自動再開待ち」、「+N」一覧は見出し 2 つ。
4. 絵: 9 体の休憩姿を agy で生成（CD-01、上限 12 回）、240px 透過 WebP `<鍵>-rest1.<sha256 先頭 8 桁>.webp`。
5. 確認: 単体テスト（仕様の例から）、手元 build を PC/スマホで `verify/home/dolls912.mjs`、配備後に配備版で同じ確認。

Lean / TLA+: 使わない。状態は既存の 5 つのままで、順序で破れる規則が無く、並びと数え方は単体テストで直接確かめられるため。
