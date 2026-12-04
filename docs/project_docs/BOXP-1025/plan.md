# BOXP-1025: kohako-home の票詳細を PC とスマホで読みやすくする

設計: vault `Projects/kohako-home/incident-board-ui-design-1022.md` 第 8 章・9.3 の推奨（本人了承済み）。
現行仕様: vault `Projects/kohako-home/kanban-board-spec.md`「票の欄の読みやすさ（BOXP-1025）」。

## やること
1. 仕様を先に書く（幅・広げる・本文の上限・字と行間・題名・札・Notes の囲み・スマホで盤の頭を隠す）
2. 仕様の値から CSS 宣言のテスト・端末の記憶のテストを書き、失敗を確かめる
3. `board.css`・`board.ts`・`home.html`・`ticketWide.ts` を実装
4. 合成の盤で main と変更後の build を PC 1440×900・スマホ 390×844 で測って比べる（`verify/home/ticket1025.mjs`）

## やらないこと
- Incident Board 本体、閲覧範囲の変更、欄の中身（節の順・編集・メモ・戻る／Obsidianで開く／×）の変更
- main へのマージ（自動で本番に反映されるため、本人の別承認まで行わない）

## 検証の判断
- Lean・TLA+ は使わない: 状態の規則は「広げるか」の 1 ビットと端末の記憶だけで、並行や順序の規則が無い。
