# BOXP-1121: Task Board runner が localllm-coder の終了しない反復 run を有限時間で止める

## 背景

localllm-coder（pi + ローカルモデル）の run が、作業後も同じ操作を反復して終了の印を出さず何時間も走り続けた（BOXP-1111 run 20261207T092000Z: 約 4 時間・約 220 回、BOXP-1118 run 20261207T132023Z: 約 3 時間・約 450 回。どちらも手動 TERM）。停止条件は無出力の idle timeout（7200 秒）だけで、出力が続く限り止まらない。手動停止（exit 143）は「1 時間後に同じ担当で再試行」の待機になり、同じ反復が再発し得た。

## 仕様

Obsidian `Projects/localllm-coder-pr-route/spec.md` の「終わらない run の停止（BOXP-1121）」。

- 上限: 全体時間 `CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_SECONDS`（既定 7200）、総ツール呼出し `..._MAX_TOOL_CALLS`（既定 250）、反復 `..._REPEAT_WINDOW`/`..._REPEAT_MAX_DISTINCT`（既定 20 回中 8 種類以下）。0 で無効、不正値は既定。
- 既定値の根拠: 過去の localllm-coder run 記録 7 件で、終了の印を出した run の最長は 96 分・113 回（BOXP-371）、正常 run の直近 20 回中の異なる操作の数は最小 16。
- events.jsonl は前回位置からの増分を 1 回 16 MiB まで、1 行 64 KiB までだけ読む（runner 本体のメモリ規則）。
- 止め方は idle と同じ（プロセスグループへ TERM→5 秒→KILL）。後処理は従来どおり。
- 止めた後: 成果（差分・pr.md、他の停止理由なし、既定モデルのみ）が揃えば `owner-acceptance` として通常の公開経路（公開条件 2〜7・固定手順・確認用PR記録）。揃わなければ runner の定型文で `blocked` + `TASK_BOARD_WAIT_REASON: owner-decision`（Waiting・再確認予約・1 時間後再試行に入らない）。lifecycle へ渡す exit は 0、実際の終了コードは evidence の `:process-exit`。
- Notes に `上限停止 run=<id>: <kind> (<detail>) → …` を 1 行（同じ run は 1 回、ロック所有時のみ）。

## 既定モデル（TD-01、本人指示 2026-12-07）

- localllm-coder の本番既定を通常版 `qwen4-35b-a3b` へ。本番値は boxp/lolice `argoproj/codex-workspace/deployment.yaml` の `CODEX_TASK_BOARD_LOCALLLM_CODER_MODEL`（boxp/lolice#1790）。runner のコード既定も同じ値に揃える。
- router preset と pi の models.json には登録済みで変更不要。

## テスト

- self-test（`bb task_board_runner.bb test`）: 上限の読取、増分読取（チャンク分割・toolCallId 無視・64 KiB 超の行・窓の保持数）、判定表、増分ファイル読取、停止後の結果、Owner 判断待ちの最終メッセージ（自動再確認なし）、Notes 行、プロセスグループ停止と自然終了の区別。実装前にスタブで 10 件 FAIL を確認。
- `tests/codex-workspace/localllm-coder-limit-test.sh`: 実際の閉じ込めの中で終わらない fake pi を動かし、(a) 反復→`tool-repeat`→公開手順が呼ばれ Notes に上限停止行と確認用PR記録、(b) 時間上限・pr.md なし→owner-decision の blocked・公開なし。閉じ込めが使えない環境ではスキップ（既存の sandbox テストと同じ）。

## 形式手法

Lean・TLA+ は使わない。停止判定・停止後の結果は観測値から結果を返す関数で、順序に依存する状態機械の規則を増やさない。監視は runner の単一ループで、交錯は「上限判定と自然終了の競合」だけ（判定直前に生存を再確認する既存の idle と同じ扱い）。

## 範囲外

- idle timeout の扱い、llama-server・pi の設定、確認用PRの実経路再試験（BOXP-1110 側）。
