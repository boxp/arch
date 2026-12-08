# BOXP-1143: 本人が PR 単位で Claude を正式な独立レビュアーに指定できるようにする — 計画

現行仕様: Obsidian vault `Projects/task-board-review-reviewer-designation/spec.md`（規則 1〜9・例 1〜11）

## 方針

- 既定の必須レビューは Codex のまま。runner は自分で切り替えない（Codex の拒否後の自動切替・再送もしない）。
- 本人の指定は、票の Conditions の【承認】（既存の Owner 経路・本人返信つき・封印・未取消の検証 `review-owner-approvals`）で、本文先頭 `独立レビュアー: claude <PR URL> <40桁 head>` のものだけ。
- 適用は「PR 一致・head が CI/mergeability を判定した版と完全一致・run の担当が Claude 系でない」のときだけ。それ以外は既定 Codex（使わなかった理由を記録）。
- Claude は新しい `claude --print` セッション、`Read,Grep,Glob` のみ・MCP なし・セッション保存なし・資料束ディレクトリ内。依頼文は Codex と同じ runner 生成の文面。
- 判定・止める基準・head 一致・CI・予算は既存のまま。Claude が結果を返さなければ `claude_review_failed`（再実行・切替なし、本人待ち）。
- gate 結果・run summary・pr-gate-diagnostic に `{:agent "claude" :designation "CD-NN" :head SHA}` を残す。

## 手順

1. 仕様 note（vault）と spec-index 登録
2. テスト `tests/codex-workspace/task-board-review-reviewer-designation-test.bb` を先に書き、失敗を確認
3. `task_board_runner.bb` を実装し、新旧の review 系テストを通す
4. PR → CI・gate → マージ → image 配備後の /opt runner 反映確認

Lean/TLA+ は使わない（状態を持たない 4 条件の論理積で直接テストで足りる。版の競合は既存の head 一致規則が扱う）。
BOXP-1136 / PR #16411 には触れない。
