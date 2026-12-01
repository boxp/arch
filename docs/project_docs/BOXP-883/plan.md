# BOXP-883: Task Board の Waiting レーン（条件待ちの自動再開と本人待ち通知の分離）

仕様の正本: Obsidian vault `Projects/task-board-waiting-lane/spec.md`（第1段階で claude-fable が作成、本人承認済みの二段階依頼）。
このファイルは実装の段取りだけを書く。

## 段階（仕様 8 章）

| 段 | 内容 | PR |
|---|---|---|
| S0 | Lean モデル（`tests/codex-workspace/wait-model/`）と手順の再生、仕様由来の単体テスト | PR1（この PR） |
| S1 | 読む側: runner が `## Waiting` を読む・Waiting では開始しない・待機記録の sweep（R3〜R6・R8・R9）・本人入口 `wait-reserve` / `wait-cancel` / `wait-list` / `wait-audit`。run 結果から入る経路は flag `CODEX_TASK_BOARD_WAITING_LANE`（既定 off） | PR1（runner 部分） |
| S1 続き | events（Waiting を snapshot で読む）・vault_writer・todos・集計（ledger/SLI/SLO/outcome/insight）・helper 2 種・dashboard（lolice）・G2 BFF・Hermes configmap | 後続 PR（リポジトリごと） |
| S1 続き | run の結果 `waiting` / `TASK_BOARD_WAIT_*` の読み取りと分類 C1〜C7、連続上限 R10、契約文（flag の後ろ） | 後続 PR（モデルに `enter` を足す） |
| S2 | 盤に空の `## Waiting` を足し、隔離票で E1・E2・E3・E6・E8 を実機で通す | 配備後 |
| S3 | flag on、契約文の切替 | |
| S4 | 既存の再確認予約つき Blocked 票の移行（`waiting-migrate`、既定 dry-run） | |
| S5 | Hermes handoff・監視規則・文書 | |
| S6 | 受入 A1〜A11、仕様を current へ | |

## 順序の決まり

読む側を先に配備する。古い runner は `## Waiting` の下のカードを見られないので、盤に見出しを足すのは S1 の runner 配備の後。
PR1 の runner は見出しが無い盤では挙動が変わらない（`wait-reserve` は見出しが無いと断る）。

## TLA+

PR1 では使わない（理由は `tests/codex-workspace/wait-model/README.md`）。run の結果から Waiting へ入る経路を足すときに改めて判断する。
