# BOXP-984: レビュー結果の形式不備でゲートが判定不能になる障害の修正

## 事象

- arch#16068（BOXP-978、run `20261203T183103Z-3879d68e-…`）の codex review gate が
  `invalid-output:prior-unresolved-without-finding` で判定不能になった。

## 切り分け（隔離入力での再現）

- 成果物 `codex-review-boxp__arch-16068.md` を `classify-codex-review` だけに通すと
  `:invalid :prior-unresolved-without-finding` を再現（finding 11 件・PRIOR 26 行）。
- unresolved の Hn（H2〜H6, H8〜H25）は**すべて**どこかの FINDING の先頭タグ列に含まれていた。
  レビュワーは同じ欠陥が過去の複数の版で別々に指摘された分を 1 所見にまとめ、
  `[prior:H14] [prior:H2] [prior:H6] [prior:H15] …` と先頭にタグを並べていた。
- 検証側（`classify-codex-review`・`review-prior-mismatch`・再試行 fingerprint）は
  先頭の 1 タグしか読まないため、2 個目以降の Hn を「FINDING 無し」と誤判定した。
- 結論: 生成側は契約（「説明の先頭に `[prior:Hn]`」）の範囲内。違反していたのは検証側の読み取り。
  prompt も複数タグの書き方を示していなかった（曖昧さ）。

## 対応（仕様 → テスト → 実装）

1. 仕様: vault `Projects/task-board-review-context/spec.md` 規則 8 に
   「1 つの所見に複数の過去指摘のタグを並べてよい」「判定不能の診断に該当の Hn を残す」を追加。
2. テスト（`tests/codex-workspace/task-board-review-history-test.bb`、実装前 12 件失敗を確認）:
   - 先頭タグ列の全 Hn を報告済みと数える／空白なしも可／本文途中の `[prior:Hn]` はタグではない
   - タグ列のどれかが resolved・履歴外なら従来どおり `prior-mismatch`
   - P0 は blocking のまま（緩めない）
   - fingerprint はタグ列をすべて除く（`[prior:H1]` と `[prior:H1] [prior:H2]` で同一 = 再試行予算を維持）
   - `prior-unresolved-without-finding` の診断に該当 Hn（形を検証した `H\d+` のみ、自由文なし）
   - prompt に複数タグの書き方の例
3. 実装: `task_board_runner.bb` に `review-finding-prior-tags` を追加し、上記 3 か所と診断・prompt を更新。

## 変えないこと

- P0/P1 の判定・予算・承認・CI の規則。判定不能を合格にしない（実物は修正後 blocking P0×2 と判定され、合格にはならない）。
- #16068/#16069 の実レビュー結果・承認・マージには触れない。

## Lean / TLA+

- 使わない: LLM 出力の形を判定する入力→出力の関数で、順序・並行の規則がない（規則 8 の既存判断と同じ）。直接テストで例を列挙。
