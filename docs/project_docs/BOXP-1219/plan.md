# BOXP-1219: Task Board Runner の Sol 系コーディング経路を GPT-6.3 Astra で試す

## 目的
Task Board Runner で GPT-6.2 Sol を使うコーディング経路だけを、試しに GPT-6.3 Astra へ切り替えて実運用で確かめる。既存の Codex サブスク (ChatGPT 認証) だけを使い、従量 API・追加クレジット・権限追加はしない。

## 対象の特定 (2026-12-12)
- 対象: `task_board_runner.bb` の `assignee->model` のうち `codex-sol` / `codex-full` (BOXP-881)。推論レベル付き (`-low` / `-medium` / `-high` / `-xhigh`) も同じ対応を通る。
- 対象外:
  - PR レビューゲート: `codex-review-model` (BOXP-1153 で gpt-6.1-terra に戻し済み。チケット本文にある「BOXP-919 で Sol」は以前の状態) で、`assignee->model` とは別。変えない。
  - 委譲: `delegate.py` の `SOL_MODEL` (エージェントが委譲先に選べる Sol 経路) は gpt-6.2-sol のまま。
  - 既存 `codex-astra` (BOXP-1213)、既定 `codex` / `codex-terra` / `codex-mini`、Claude の担当、Hermes、Novel Board、kohako-studio の表示。

## 事前確認
- codex-cli 0.177.3 のモデルカタログ: gpt-6.3-astra の推論レベルは low / medium / high / xhigh (ほかに max など) で、既定は medium。gpt-6.2-sol の既定は low。
- そのため `codex-sol-xhigh` はそのまま使える。接尾辞のない `codex-sol` は、何もしないと推論が low から medium に上がる。

## 変更
1. `assignee->model`: `codex-sol` / `codex-full` を `gpt-6.3-astra` に変える。
2. `assignee->default-reasoning-effort` (新設): 接尾辞のない `codex-sol` / `codex-full` には `model_reasoning_effort=low` を明示して、Sol の既定推論と揃える (変わるのはモデルだけになる)。接尾辞があればそちらを優先する。`CODEX_TASK_BOARD_MODEL` で上書きしたときは付けない。
3. 推論レベルの許可 (`sol-reasoning-levels` = low/medium/high/xhigh) は変えない。
4. テスト: 固定値テスト・tick テストの期待値を仕様 (このチケット) に合わせる。delegate.py の SOL_MODEL が gpt-6.2-sol のままであることを別のテストで確かめる。

## 仕様駆動・Lean・TLA+
設定値 (モデル ID と既定の推論レベル) を差し替えるだけで、状態遷移の規則は増えない。そのため Lean も TLA+ も使わない。テストの期待値はこの計画から決め、実装前に失敗することを確認した。

## 比較 (配備前、run workspace 内)
同じ課題 (Babashka で集計関数 3 つとテストを書く) を `codex exec` で両方のモデルに 1 回ずつ解かせた。条件は推論 low、Runner と同じ sandbox 設定。採点用の隠しテスト 16 件で評価した。記録は `/home/boxp/verification-artifacts/BOXP-1219/compare-1/` にある。結果の詳細はチケットの Notes と PR の本文に書く。

## 配備後の確認
- 実際の Runner で、`codex-sol` 系の run が `--model gpt-6.3-astra` で起動して正常に終わること。
- PR レビューゲートが従来どおり gpt-6.1-terra で動くこと。

## 切り戻し
通常運用に支障が出るか明らかに悪くなった場合は、`codex-sol` / `codex-full` を `gpt-6.2-sol` に戻し、`assignee->default-reasoning-effort` を消す (この PR を revert する)。
