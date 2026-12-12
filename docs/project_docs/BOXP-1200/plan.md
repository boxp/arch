# BOXP-1200: Task Board の自動継続 8 回上限を進展と停滞に基づく運用へ切り替える

設計の正本: Obsidian vault `Projects/task-board-continuation-policy/spec.md`（BOXP-1199、claude-fable）。この文書は実装の計画と段取りだけを書く。

## 方針

- 回数の上限を撤廃する判定（spec 4〜9 章）を、純粋な関数 `continuation-step`（状態 + run の事実 → 新しい状態と結果）として runner に足す。
- 環境変数 `CODEX_TASK_BOARD_CONTINUATION_POLICY` で `count`（既定・現行の 8 回）／`observe`（現行 + 新しい数えの記録）／`progress`（新しい判定）を切り替える。
- 数えは runner root の `continuation-state.edn`、予算ロックの中で 1 回だけ書く。run id で重複を防ぎ、欠けたら `summary.edn` の `:continuation` から戻す。
- 停止の category は `stagnation-stop`（固定文、本人通知は通常の Blocked イベント 1 件）。TODO 保留は別の「TODO 保留の連続」（3 回で `todo-gate-exhausted`）。

## 段取り

1. 仕様（vault、済）→ Lean モデル（`tests/codex-workspace/continuation-model/`）→ テスト（単体・再生・e2e）→ 実装。
2. この PR を通常の CI と P0/P1 レビューで merge。既定 `count` なので配備しても本番の動きは変わらない。
3. lolice の環境変数で `observe` に切り替え（3 日かつ継続 run 30 件以上を spec 11 章の基準で確認）。
4. `progress` に切り替え。隔離した vault と偽の担当で 9 回超の継続と無進展での停止を配備版で通し、本番では環境変数の読み戻しと最初に通算 9 回を超えた票の Notes を確認。
5. Lean 検査を必須 CI（`test-task-board-lock-model.yml` の `models=`/`tests=`）に載せる後続 PR（CI 定義の変更なので本人の確認つき）。

## 切戻し

- 条件と方法は spec 11 章。環境変数を `count` に戻すだけで、`continuation-budget.edn` は切り替え前の回数のまま残る。`continuation-state.edn` は消さない。
- 配備時点で Blocked の票は自動で再開しない。まとめての再投入・履歴や claim の手編集はしない。

## しないこと

履歴・claim・lock の手編集、他票の一括再投入、追加課金、権限付与。
