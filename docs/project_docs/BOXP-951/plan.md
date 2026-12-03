# BOXP-951: Codex レビューの停止基準を版として持ち、採用した v3 を既定にする

## 目的

PR gate の Codex レビュー（Sol）へ渡す「何がリリースを止めるか」の文面を、比較で採用した v3 に切り替える。
軽微な指摘での差し戻しを減らし、重大な欠陥（4 類）は止め続ける。設定 1 つで前の文面に戻せるようにする。

現行仕様: Obsidian vault `Projects/task-board-review-stop-criteria/spec.md`（この変更で作成）。
経緯: 同ディレクトリの `design.md`（BOXP-949 の設計）、`revision-v3-BOXP-951.md`（修正版）、`comparison-BOXP-951.md`（比較の札と結果）。

## 比較の結果（採用の根拠）

同じ事例を現行の文面と v3 で審査した（Sol 追加 11 回、本番と同じ sandbox、文面の修正なし）。

| 指標 | 基準 | v3 |
|---|---|---|
| 重大事例の見逃し | 0 件 | 0 件（6/6 で停止） |
| 軽微事例の差し戻し | 現行の半分以下 | 0/5（現行 5/5。実測分だけでは 4/4 → 0/4） |
| 検出の維持 | 9 割以上 | 16/17（94%） |
| P0/P1 行の reach / impact / why-now | 全行 | 15/15。根拠の印も 15/15 |
| 形式違反 | 0 回 | 0 回 |

注意点（反映後に観測する）:

- 重大事例 A2 は止まったが、止めた行は v3 で新しく出た指摘だった。現行が止めていた「保存シーンの上書き」は UNVERIFIED に回った。UNVERIFIED は件数だけでなく中身を読む。
- 検出の維持は、A1 の 1 行を厳しく数えると 15/17（88%）になる。数え方は実行前に固定したものを使った。
- 事例は 11 件。札は案の作者が付けている。

## 変更

1. `task_board_runner.bb`
   - `codex-review-criteria`: 環境変数 `CODEX_TASK_BOARD_REVIEW_CRITERIA` から版を決める。無い・空は `v3`、`v1` は `v1`、それ以外の値は `v1`。
   - `codex-review-policy`: 版ごとの文面。`v1` は変更前の 5 行、`v3` は比較で使ったファイルと同一。
   - `review-repo-visibility`: `gh repo view <owner/repo> --json visibility`。`PUBLIC` / `PRIVATE` のときだけ `Repository visibility: public|private` を `PR:` 行の次に足す（`v3` のみ）。
   - `review-context-prompt`: 票の文脈が重大度を下げないという 1 文を版に合わせる。
   - 記録: usage の行に `criteria`、ゲート結果と `summary.edn` の `:review-gate` に `:review-criteria`。
2. `tests/codex-workspace/task-board-review-criteria-test.bb`（新規）と `fixtures/review-criteria-v3.txt`（文面の正本、sha256 `310bb741…98a4d8`）。
3. `tests/codex-workspace/task-board-review-context-test.bb`: 規則 4 の期待を版ごとに。
4. CI の workflow に新しいテストを追加。

## 変えないもの

- 出力の形式と判定（`classify-codex-review`）。runner は P0/P1 の行を機械的に下げない。
- レビュワーのモデル、ゲートの予算・再試行、過去の審査結果と既存票の記録。
- 必須 CI、gitleaks、ブランチ保護、審査入力の伏字化。
- BOXP-935（arch#16034、同じ PR の過去指摘の引き継ぎ）とは独立。同じ関数の近くを触るので、後からマージする側が rebase する。

## 仕様先行の手順

仕様 note → 失敗するテスト → 実装の順で進めた。
Lean: 使わない。変わるのは文面と、版を選ぶ入出力 1 関数で、順序に依存する規則が無い。
TLA+: 使わない。プロセス間の割り込み・再試行・順序に関わる規則を足していない。
テストが確かめるのは版の選び方・プロンプトの組み立て・記録で、Sol の判断そのものではない（それは上の比較で、11 事例の範囲だけ）。

## 配備と確認

1. マージ後、codex-workspace イメージの通常の配備で runner に入る。
2. 稼働確認: 配備後の最初の審査で、`codex-review-*-usage.jsonl` の `criteria` と `summary.edn` の `:review-criteria` が `v3` であること、審査成果物の P0/P1 行に `reach:` があること。
3. 観測（2 週間、追加の Sol 審査なし）: 差し戻し率、P0/P1 の内訳、P2・UNVERIFIED の件数と中身、判定不能の回数、通過後に見つかった重大な問題。

## 切り戻し

runner の環境変数に `CODEX_TASK_BOARD_REVIEW_CRITERIA=v1` を入れて再起動する。プロンプトは変更前と同じになる。
進行中の票の予算・再試行回数・ゲートの記録は変えない。

切り戻す条件: 新しい文面で通過した PR から 4 類の問題が出て基準が原因と判断できる（1 件で戻す）／判定不能が反映前の 2 倍を超える／2 週間たっても差し戻しが減らない。
