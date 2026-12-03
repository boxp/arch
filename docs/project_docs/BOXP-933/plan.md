# BOXP-933: PR gate 累積失敗の票枠を実 PR 数 × 20 に変更する

## 背景

- 本人指示: Task Board runner の PR gate 累積失敗に対する票全体の標準自動再試行枠を、実 PR 数 N × 10 から N × 20 に変更する。
- 現行仕様（vault `Projects/task-board-gate-budget/spec.md`、BOXP-448/450/673/753）: ticket 上限 =
  max(unit × max(1, N), unit + 旧 grant) + 追加 grant + レビュー補充。unit = 10（環境変数で下げることだけできる）。

## 方針

- unit（`gate-failure-budget-max`）を 10 → 20 にする。式・N の数え方（持ち主・除外・Notes だけの PR は数えない）・
  `max(1, N)`（PR 未作成でも 1 件分）・旧 grant の下限・追加 grant・停滞レビュー補充（残枠を基本枠 = unit × max(1, N) まで戻す差額だけを加算。例: N = 1 で 15/20 なら補充 15）は変えない。
- 環境変数 `CODEX_TASK_BOARD_GATE_FAILURE_BUDGET` は従来どおり下げる方向だけ（上限 20 に clamp）。
- PR ごとの旧上限（監査のみ、停止に使わない、BOXP-450）は「旧上限」の意味を保つため min(10, unit) + PR grant のまま。
- 停止報告（Notes・通知）と `gate-budget-status` は同じ計算を使うので、`PR数N=1×20` のように新しい値を自動で表示する。
- 維持: 通常 CI・独立レビュー P0/P1・PR 共有排他（予約）・失敗履歴（append-only）・正規の個別 grant。
- しないこと: 既存 grant の重複付与（BOXP-918 で付与済みの 10 回は今回の grant ではない）、失敗数の reset、ledger の書き換え、
  止まっている他票の一括再開（runner は Blocked/boxp を自分で戻さない）、自動継続回数・短期 retry・その他予算の変更。

## 手順（spec-first）

1. 仕様: vault の現行仕様 note の unit・具体例（unit = 20）・BOXP-933 の扱い（停止中票・918 の形・表示）を更新。
2. Lean: 規則の形は変わらず unit の値だけが変わる。モデルは unit = 2 で再生しているので定理・手順はそのまま有効。
   コメントの「実装の既定」だけを 20 に直す。TLA+ は不要（新しい並行性・順序の規則を足さない）。
3. テスト: runner self-test に仕様の例から期待値を取った 15 件（実装前に 12 件失敗を確認）。
   シェルテストの期待値（BOXP-369 境界 20/20、448 の N=2 で 10/40、grant 並行 28）を更新。
4. 実装: `gate-failure-budget-max` 20、PR 旧上限に `gate-failure-budget-legacy-pr-unit` 10。

## 検証

- runner self-test 全件、gate budget 系シェルテスト、モデル手順の再生テスト（unit = 2）。
- live ledger のコピーで配備版と新版の `gate-budget-status` を比較（ledger は不変）。
- merge → codex-workspace image 更新 → 配備版 runner の source 一致 → 実 CLI で票上限が 20 × max(1, N) になっていることを確認。

## 影響の事前確認（live ledger のコピー、2026-12-03）

配備版（main 68738d1）と新版の `gate-budget-status` を、同じ ledger のコピーで比較（失敗数は不変、上限だけが変わる）:

| ticket | 状態 | 配備版 | 新版 |
|---|---|---|---|
| BOXP-918 | in-progress | 10/20（N=1、追加 grant 10） | 10/30（grant は追加しない） |
| BOXP-926 | blocked/boxp | 10/10 停止 | 10/20（runner は自分で再開しない） |
| BOXP-658 | blocked/boxp | 15/16（N=1、追加 grant 6） | 15/26 |
| BOXP-883 | waiting | 11/150（N=15） | 11/300 |
| BOXP-409 | backlog | 12/20（N=2、旧 grant 4） | 12/40 |
