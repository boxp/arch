# BOXP-1207: kohako-home の長いプレビューに先頭・末尾へ移るボタンを実装する

設計（正本）: vault `Projects/kohako-home/preview-jump-ends-1206`（BOXP-1206、claude-fable）。現行仕様: vault `Projects/kohako-home/note-preview-spec`「先頭・末尾へ移るボタン（BOXP-1207）」と `kanban-board-spec` の同名の節（この票で設計の第 3・4 章を移した）。

## 範囲

- ノートのプレビュー（`#note-preview-body`）と盤の票の欄（`#board-ticket-body`）に、前半は `↓ 末尾へ`・後半は `↑ 先頭へ` に替わるボタンを 1 つ足す。
- 変えないもの: BFF・読み取り口・認証・非公開の境界・URL・戻り方（LinkNav）・ほかのボタン。障害の詳細・相談の欄・`元の位置へ` は範囲の外。

## 手順

1. 現行仕様 2 つへ J1〜J7・例の表・J4 の状態・見え方を移す。
2. 例の表から `src/home/jumpends.test.ts` を書き、失敗を見る（部品が無い状態で失敗）。
3. `src/home/jumpends.ts`（`jumpView`・`jumpTarget`・`jumpLabel`・`EndFollow`・`attachJumpEnds`）を実装し、`notepreview.ts`・`board.ts` から送る所とボタンを渡す。ボタンは `home.html` で送る所の兄弟に置く。見え方は `board.css`。
4. 実ブラウザー（`verify/home/jump1207.mjs`、BFF はモック・合成のノートと票だけ）で PC 1280×800・スマホ 390×844 を確かめる。
5. PR・CI・codex review → マージ（kohako-studio の本番へ自動反映）→ 本番の家で PC とスマホ幅の実画面を確かめる。

## Lean・TLA+

使わない。出す・向きは 3 つの数から決まる入出力の関数、J4 は「合わせない／合わせ直す」の 2 状態でやめる条件を並べただけ（並行・再試行・順序の入れ替わりがない）。例の表を直接テストにする。
