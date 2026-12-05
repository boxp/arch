# BOXP-1045: 家の票の欄とノートのプレビューに埋め込み画像を出す

## 目的
BOXP-1017 の票の欄（盤）とノートのプレビューで、vault 内画像の Obsidian 埋め込み `![[画像]]` と標準の画像記法 `![](attachments/…)` を本文の位置に表示する。本人だけ・読むだけ、vault の外と外部画像は取りに行かない。

## 仕様（現行仕様ノート）
- vault `Projects/kohako-home/note-preview-spec.md`「埋め込み画像（BOXP-1045）」（候補のパスの表・例）
- vault `Projects/kohako-home/kanban-board-spec.md`「票を開く」に 1 行（票のパス `Tickets/BOXP-N.md` を基準）

## 実装
- `web/src/home/markdown.ts`: `InlineContext.base`（基準のノート）がある時だけ、`![[…]]` と スキーム無しの `![…](…)` を候補つき画像にする（`embedCandidates`）。取得は既存の `GET /kohako/api/v1/vault-image` を候補の順に試す。対応外は `添付: …` の文字、`![[ノート]]` はノートのリンク。
- `board.ts`（票の欄の節）・`notepreview.ts`（プレビュー）から `base` を渡す。会話・受信箱は今のまま。
- BFF・読み取り口・権限・画像の形式とサイズの上限は変えない。

## 確認
- `web/src/home/embed.test.ts`（仕様の表から期待値、実装前に失敗を確認）
- `verify/home/embed1045.mjs`（合成のノート・票・その場で作る PNG、PC/スマホ/320 幅）
- Lean・TLA+ は使わない（候補は入出力の関数、試す順は 1 画像内の逐次で並行なし）。

## 範囲外
本番反映・本番へ自動反映されるマージ（別承認）。
