# BOXP-1141: 必須レビューが結果を返さずに終わったとき、承認済みの票を本人待ちにしない

## 問題

PR gate の必須レビュー（`codex exec` による codex review）が終了コード 0 以外で終わると、runner は理由を問わず
`:failure-kind :command-error`・`:retryable? false` とし、票は Blocked（本人待ち）になって本人に通知されていた。
stderr も失敗の理由も残さないため、原因はセッション記録を手で読まないと分からなかった。

## 過去の例（2026-11〜12、8 件）

| 理由 | 件数 | 実際の対処 |
|---|---|---|
| OpenAI 側の安全判定 `cyber_policy` による打ち切り（80〜240 秒） | 6 | 2 件は同じ版のかけ直しで所見が返ったが、2 つの PR で同じ版が 2 回続けて拒否された |
| 差分が入力上限 1,048,576 文字を超えた `input_too_large`（1〜4 秒） | 3 | 担当が差分を正規の方法で小さくした |

## 方針

仕様: Obsidian `Projects/task-board-review-command-failure/spec.md`

1. 失敗の理由を列挙値だけで読む（`codex exec --json` の `turn.failed`/`error`、stderr の `input_error_code`、codex セッション記録の `task_complete.error.codex_error_info`）。本文は保存しない。
2. 分類: 一過性（接続/サーバー系）/ 安全判定（`cyber_policy` など）/ 入力超過 / 本人（それ以外・不明）。
3. 一過性は同じ head で gate 内で 1 回だけ再実行（既定 1、0〜2）。なお失敗なら再試行可能として担当に戻す。
3b. 安全判定は一時障害と区別し、同じ要求を自動で再送しない（再実行も再試行もしない）。上流の公開 issue（openai/codex #57715・#62756・#65709）は OPEN で修正も回答もなく、同じ作業で繰り返し拒否される報告なので、かけ直しで通るとは見なさない。Blocked にして、診断 `codex-review-provider-refusal` に復旧条件（同じ head の再提出を判断者が 1 回認める / 認められた別の正規レビュー経路 / 上流の修正）を書く。
4. 入力超過は再実行せず、再試行可能として担当に戻す（差分を正規の方法で小さくする指示つき）。
5. 本人の分類は従来どおり再試行なし → Blocked。
6. 再試行可能なものは既存の再試行枠（`CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT`）と gate 失敗予算だけを使う。枠・予算は増やさない。
7. どの分類でも合格にはしない。担当への指示は「言い換え・隠す・削って通さない」を含む固定文だけ。

## 変えないもの

CI・mergeability・head 一致・P0/P1 の判定、審査の文面、既存の予算・排他・履歴、認証・費用の保護。

## Lean / TLA+

使わない。列挙値 → 分類の固定表と上限つきの再実行だけで、状態を持つ部分は既存の再試行枠・予算をそのまま使う。仕様の例を直接のテストにした。

## 確認

- `tests/codex-workspace/task-board-review-command-failure-test.bb`（仕様の例 1〜10）: 実装前に失敗、実装後 pass
- 既存の review 系テストと runner の review/gate 結合ケース
