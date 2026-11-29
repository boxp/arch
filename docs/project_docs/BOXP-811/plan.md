# BOXP-811: Hermes の一時不通でも家の発言を失わず重複なく復帰させる

仕様: vault `Projects/kohako-home/delivery-recovery-spec.md`（spec_feature: kohako-home-delivery）

## 計画
1. 仕様（状態遷移・例）を vault に書く。
2. TLA+（`tests/kohako-home/tla-delivery-model/`）で「run は 1 つまで」「未送信と言った時は run が無い」「返事は run の結果だけ」を全交互順序で確認し、壊した版で違反を出す。Lean は使わない（BFF 側の規則は key と本文を変えない・sent は戻らないの 2 つで、1 手ずつは直接のテストで足りる）。
3. 仕様から期待値を取ったテスト（`bff/src/delivery.test.ts`, `web/src/home/delivery.test.ts`）を先に書き、失敗を確認する。
4. 実装:
   - `bff/src/conversation.ts`: 家の text 発言だけ、不通（送る前の確認不達・429 = 未送信、POST の timeout/5xx/切断・照会の 3 分不通 = 受付不明）の間は同じ key・同じ本文で照合し直す（2 秒→30 秒、最初の不通から 8 分）。取消・手動再試行。期間切れで初めて session を切り替える。
   - `bff/src/app.ts`: 照会に `delivery`・`retryable`、`POST requests/{id}/retry`（owner のみ）。
   - `web`: 再接続待ち・受付確認中の表示、確認できずに終わった時の言い方と「同じ発言で再確認」ボタン。
5. 通常経路で配備し、障害注入なしで家の発言が通常どおり返ることを確認する。

## 対象外
G2（眼鏡）の発言・even-g2-lab、BOXP-799 の Loki アラート、BFF 再起動をまたいだ本文の保持。
