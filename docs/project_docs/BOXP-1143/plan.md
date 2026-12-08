# BOXP-1143: 本人が PR 単位で Claude を正式な独立レビュアーに指定できるようにする — 計画

現行仕様: Obsidian vault `Projects/task-board-review-reviewer-designation/spec.md`（規則 1〜10・例 1〜13）

## 方針

- 既定の必須レビューは Codex のまま。runner は自分で切り替えない（Codex の拒否後の自動切替・再送もしない）。
- 本人の指定は、票の Conditions の【承認】（既存の Owner 経路・本人返信つき・封印・未取消の検証 `review-owner-approvals`）で、本文先頭 `独立レビュアー: claude <PR URL> <40桁 head>` のものだけ。
- 適用は「PR 一致・head が CI/mergeability を判定した版と完全一致・run の担当が Claude 系でない」のときだけ。それ以外は既定 Codex（使わなかった理由を記録）。
- Claude は新しい `claude --print` セッション、`Read,Grep,Glob` のみ・MCP なし・セッション保存なし・`--restricted` で資料束ディレクトリ内に読み取りを閉じる（パスの無い許可規則・追加ディレクトリは渡さない）。依頼文は Codex と同じ runner 生成の文面。
- 判定・止める基準・head 一致・CI・予算は既存のまま。Claude が結果を返さなければ `claude_review_failed`（再実行・切替なし、本人待ち）。
- gate 結果・run summary・pr-gate-diagnostic に `{:agent "claude" :designation "CD-NN" :head SHA}` を残す。
- 資料束の作成が失敗しても読めた承認は保持する。この head への指定があるのに資料束が無い、または票を読めず指定の有無が分からないときは、Claude も Codex も走らせず `reviewer_designation_unresolved` で止める（fail-closed）。

## 手順

1. 仕様 note（vault）と spec-index 登録
2. テスト `tests/codex-workspace/task-board-review-reviewer-designation-test.bb` を先に書き、失敗を確認
3. `task_board_runner.bb` を実装し、新旧の review 系テストを通す
4. PR → CI・gate → マージ → image 配備後の /opt runner 反映確認

Lean/TLA+ は使わない（状態を持たない 4 条件の論理積で直接テストで足りる。版の競合は既存の head 一致規則が扱う）。
BOXP-1136 / PR #16411 には触れない。

## 設計の見直し（2026-12-08、同一ファイルで P0 が 3 回続いたため）

codex review の P0 は 2 つの根本原因に分かれていた。どちらも列挙型の対処を重ねていたのをやめ、fail-closed に置き換えた。

- A「本人の指定を読み落として既定 Codex で合格する」（資料束作成失敗・URL 表記ゆれ・`.diff`/`.patch`）: 「独立レビュアー」を含む検証済み【承認】が正確に読めず、この PR を指しうる（PR 参照なしも含む）ときは、Claude も Codex も走らせず `reviewer_designation_unresolved` で止める。
- B「本人の非公開の文が Claude に届く」（パス制限なし Read・返信参照・参照票の本人返信の引用）: 伏せ字の列挙をやめ、Claude には vault 由来の内容を一切渡さない（許可リスト: 固定の契約文・PR URL・head・語彙で絞った過去所見・差分）。作業場所も資料束ではなく run ディレクトリ内の専用ディレクトリ。

## 追補 (2026-12-08, codex review P0 run 20261208T061533Z)

- Claude には票を渡さないため、未確認 (CODEX_REVIEW_UNVERIFIED 等) 付きの clean が合格になる経路があった。仕様 規則 6.1: 指定 Claude レビューは合格の確かさを下げる注記が 1 つでもあれば合格にせず `claude_review_unverified` (owner, 再試行なし, Codex へ切替なし) で止める。Codex の扱いは変えない。例 19 のテストを追加。
