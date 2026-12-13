# BOXP-1234 コメントと下書き

現行仕様: vault `Projects/kohako-home/note-preview-spec.md`（BOXP-1234 未反映節）。設計 `doc-review-design-1232.md` 第9章順2、3.2・3.3・4・5のみ。依頼系は含めない。

1. 日本語仕様・例・状態図とLean/TLA+判断を記載。
2. コメント状態遷移をLeanで証明し列挙、仕様由来のテストを先に失敗させる。
3. runnerの既存applyへreview-add/edit/stateを追加。原本保護、パス・symlink、競合・再送を検証。
4. BFF の本人専用 board/apply と既存 notes を利用する。Markdown の段落・選択文、PDF のページ・点を記録し、改版時は表示だけを付け直す。
5. 合成資料で PC・スマホ間の操作、古い更新の拒否、位置不明を試験する。CI と独立レビュー後にマージし、runner・BFF・web の反映と動作を確認する。
