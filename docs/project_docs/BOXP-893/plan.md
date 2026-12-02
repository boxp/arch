# BOXP-893: kohako-home 受信箱の長い通知が左右に見切れる表示の修正

## 原因
`#inbox-detail` は横並び折り返しの flex。子の本文 `.md` は既定の `min-width:auto` のため、子孫のコードブロック（`white-space:pre`）の 1 行長まで広がり、`.md pre{max-width:100%}` も広がった本文幅を基準にしていた。ドロワー（`overflow:auto`）が横にはみ出し、右端が切れ、横に動くと見出し・本文・返信欄の左端も切れる。

## 修正
詳細欄の子（p / div / textarea）に `min-width:0; max-width:100%; box-sizing:border-box`。コードブロックはブロック内だけ横スクロール（中身は変えない）。

## 検証
- vitest: CSS 宣言の回帰テスト（修正前に失敗・修正後 800 件 PASS）
- 実ブラウザ（Playwright 1.56.1 Chromium、BFF モック、合成通知）: 横向きタブレット 1280×800 / 1920×1200、スマホ縦横、デスクトップで、ドロワー・ページの横はみ出しなし、見出し・本文・コード・返信欄・送信・閉じるが内側、コード全文とリンク先不変、送信と閉じる操作可。修正前は 5 画面すべて FAIL、修正後すべて PASS。
- 配備後: 配備イメージの配信物で同じ検証を再実行。

## Spec / Lean / TLA+
仕様は vault `Projects/kohako-home/inbox-layout-spec.md`（kohako-home-inbox-layout）。状態・順序の規則のない CSS 配置のみのため Lean / TLA+ は使わない。
