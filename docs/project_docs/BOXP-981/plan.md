# BOXP-981: Hermes 再起動後に kohako-home の送信が復帰するまでの停止時間を短縮する

## 実測（2026-12-03, Hermes Pod 内ログ agent.log*/gateway.log* と k8s events, 読み取りのみ）

SIGTERM から Hermes API 受付再開（`API server listening`）までの内訳（ai-ops-metrics の 600 秒待ちを BOXP-857 で直した後の 9 回）:

| 区間 | 実測 | 内容 |
|---|---|---|
| SIGTERM → gateway 停止 | 3〜5 秒（実行中の API run がある時 45〜71 秒） | drain。家の発言の run を待つ |
| gateway 停止 → 新 gateway プロセス | 51〜79 秒 | 旧 Pod 削除・Longhorn volume の付け替え（17:50 の例で sandbox 準備 32 秒）・s6 初期化 約 20 秒 |
| 新プロセス → control socket | 60〜80 秒（11-29 頃は 26〜29 秒で増加中） | Hermes 本体の起動（sessions.json 1763 件・state.db 5.8GB の経路照合と推定。上流コード） |
| control socket → API 受付 | 4〜7 秒 | アダプタ接続・turn 準備 |
| **合計 SIGTERM → API 受付** | **127〜164 秒** | drain 3〜5 秒の回の合計。drain 45〜71 秒の値は API run 実行中の別の再起動の値で、その回の合計はこの範囲に含まれず（その分長い）、区間ごとの突き合わせは再集計していない |
| BFF の再確認待ち（家の発言を不通中に送った時） | 平均 13.1 秒 / 最大 29 秒 | 2 秒から倍・最大 30 秒の待ち |
| 家の画面の追従 | 1 秒間隔 | 変更不要 |

## 今回の変更（小さく可逆）

- BFF（`apps/kohako-studio/bff/src/conversation.ts`）の照合待ちを 1 秒から倍・最大 5 秒へ。
  - 同じ実測の停止時間で、受付再開から BFF 送信までの空白は 平均 13.1 秒 → 2.0 秒、最大 29 秒 → 4 秒（不通中の送信時刻を 1 秒刻みで全列挙した計算）。
  - この推計は不通中の問い合わせが即座に失敗する（接続拒否）場合に限る。5 秒は失敗後の待ちの上限で通信時間を含まない。`GET /v1/toolsets` が無応答なら 10 秒、`POST /v1/runs` が無応答なら長いタイムアウトを待つため、その経路では 5 秒を超えうる（今回は変えない）。
  - 発言 ID（Idempotency-Key）・本文・8 分の照合期間・sent の扱いは変えない＝BOXP-811 の欠落・二重実行防止はそのまま。
  - 仕様: vault `Projects/kohako-home/delivery-recovery-spec.md` 決まり 4 と例を更新。テストは仕様の 1・2・4・5・5 秒から期待値を作り、旧実装で失敗（2・4・8・16・30）を確認してから実装。
- Lean / TLA+: 使わない。変更は待ち時間の値だけで、順序の規則（同じ key・同じ本文・sent は戻らない）は変えておらず、BOXP-811 の TLA+ モデル（時間を持たない交互順序）の対象は変わらない。

## 残る待ち（別判断）

- Hermes 本体の起動 60〜80 秒（増加傾向）: 上流コード・state.db/セッション経路データの量に依存。整理（データ削除）や上流修正は別判断。
- Pod の作り直しと Longhorn の付け替え 50〜80 秒: Recreate + RWO の構成上。恒久レプリカや状態共有は別判断。
- cloudflared 更新による Hermes Pod 再起動（例: 2026-12-03 17:50 は cloudflared v2026.12.0 更新）: BOXP-980 で分離予定（別効果として扱う）。

## 確認

- BFF: typecheck・biome ci・vitest 全件。
- 配備後: 本番の会話を測定のために切らない。次の通常の Hermes 再起動（配備）で、同じ発言 ID について Hermes の `API server listening`（受付再開）、BFF が POST を受け付けられた時刻（run 作成）、開いた画面に最初の正常な返信が出た時刻をそれぞれ記録し、変更前の実測と比べる。`delivery_waiting` は失敗後に次の待ちへ入る時点のログで、受付再開や返信表示そのものではないため補助にとどめる。
