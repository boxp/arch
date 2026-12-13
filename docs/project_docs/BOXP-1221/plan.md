# BOXP-1221: Codex 直接指定を Sol へ戻し、Claude からのコーディング委譲だけを 6.3 Astra にする

## 背景
BOXP-1219（PR #16717）で直接担当 `codex-sol` / `codex-full` を gpt-6.3-astra に変えたが、本人の意図は
「Opus 等の親エージェントが子 Codex へコーディングを委譲する経路だけ」を Astra にすることだった。

## 現行の実ルーティング（調査結果）
- 直接担当: runner `assignee->model`（PR #16717 後は codex-sol / codex-full = gpt-6.3-astra、接尾辞なしは推論 low 固定）。
- 委譲: `delegate.py run` が `codex exec --model <CODEX_TASK_BOARD_MODEL または gpt-6.1-terra>` を起動する。
  Sol が選ばれるのは親が `CODEX_TASK_BOARD_MODEL=gpt-6.2-sol` を付けたときだけ（BOXP-881）。
  実績（runs/*/delegation.json）: terra 677 件、sol 1 件、exempt 1220 件。

## 変更
1. PR #16717 のコード差分を戻す（runner の対応表・既定推論固定・固定値テスト、runner-test.sh、kohako-studio の人形表とテスト）。
   `docs/project_docs/BOXP-1219/plan.md` は履歴として残す。現行仕様 model-dolls-home-spec 5 章の例 2 も灯守りへ戻す。
2. `delegate.py run coding` を追加。親が Sol 経路（`CODEX_TASK_BOARD_MODEL=gpt-6.2-sol`）を求めたコーディング委譲だけ gpt-6.3-astra で起動。
   `run`（非コーディング）、既定 terra、PR レビュー、明示 codex-astra、既定 codex、Hermes は不変。
   証跡に `task` / `requested` を残し、verify は coding + Sol 要求の証跡でだけ Astra を受け入れる。
3. runner の委譲 prompt に `run coding` の使い分けを追記し、固定値テストで `CODING_SOL_MODEL = 'gpt-6.3-astra'` を確認。

仕様: vault `Projects/task-board-delegation-model/spec.md`（現行仕様、例の表）。
Lean / TLA+: 使わない（入力から起動モデルと verify 可否を決める表引きだけで、順序・並行に依存する規則がない）。

## 確認
- `tests/codex-workspace/delegation-test.py`（仕様の例から期待値、実装前に失敗を確認）
- `bb task_board_runner.bb test`、runner-test.sh のモデル経路ケース、bff dolls テスト、check-dolls.sh
- 配備後: 直接 codex-sol 確認票が gpt-6.2-sol で正常終了すること、Claude 親からの `run coding` + Sol 要求の委譲が gpt-6.3-astra で正常終了すること（証跡とセッション記録）。
