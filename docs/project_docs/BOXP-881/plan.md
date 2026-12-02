# BOXP-881: Task Board runner の Sol 系を GPT-6.2 Sol へ切り替える

## 目的
本人承認のもと、Task Board runner の `codex-sol` / `codex-full`（と `-low`/`-medium`/`-high`/`-xhigh` 付きルート）を `gpt-6.1-sol` から `gpt-6.2-sol` に切り替える。
TD-01: Opus/Fable などから内部委譲で Sol を選ぶ経路と委譲ガイドも 6.2 Sol に揃える。

## 事前確認
- codex-cli 0.172.0 の models_cache に `gpt-6.2-sol`（low/medium/high/xhigh/max/ultra）がある。
- 既存サブスクリプション経路（ChatGPT ログイン）で `codex exec -m gpt-6.2-sol -c model_reasoning_effort=low` が正常応答。CLI 互換対応は不要。

## 変更
1. `task_board_runner.bb`: `assignee->model` の codex-sol / codex-full を `gpt-6.2-sol` に。Sol の推論レベル（low/medium/high/xhigh）は据え置き。
2. Fable / Opus 向け委譲ガイド文を `gpt-6.2-sol` に更新し、委譲で選ぶ方法（`CODEX_TASK_BOARD_MODEL=gpt-6.2-sol`）を明記。
3. `delegate.py`: verify が「既定ルート（または上書き）」か `SOL_MODEL=gpt-6.2-sol` の証跡を受理し、セッション実モデルが証跡のモデルと一致することを確認する。`gpt-6.1-sol` など他モデルは受理しない。
4. runner 自己テストに `delegate.py` の `SOL_MODEL` と codex-sol ルートの一致検査を追加。

## 変えないもの
既定 `codex`（gpt-6.1-terra）、terra/mini/astra、Claude ルート、Hermes / コハコ（dolls.ts, Hermes SKILL.md）、novel-board runner、認証方式。新規課金・API キーなし。

## 仕様・モデル
設定値の切替と委譲検証の受理モデル追加のみで、順序に依存する状態遷移はない。Lean / TLA+ は不要（入出力を直接テストで確認）。

## 検証
- `bb task_board_runner.bb test`、`task-board-runner-test.sh`（モデル/推論ルーティング）、`delegation-test.py` を先に期待値変更→失敗確認→実装で通過。
- マージ・配備後、無害な検証票で (a) 直接担当 codex-sol の実モデル、(b) Claude からの Sol 内部委譲の実モデルと正常終了を確認。

## 切り戻し
`assignee->model` と `SOL_MODEL` を `gpt-6.1-sol` に戻す PR を revert で出して再配備。
