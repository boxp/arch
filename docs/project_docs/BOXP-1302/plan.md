# BOXP-1302: Even AI から本人が対象を確かめて承認する「声の確認」の隔離試作

仕様（現行・隔離試作の範囲）: vault `Projects/kohako-even-g2/evenai-confirm-spec.md`（spec_feature: `kohako-evenai-confirm`）。本人向けの入口: 同じフォルダの `evenai-confirm-owner-entry.md`。
稼働中の決まり（vault `Projects/kohako-even-g2/custom-agent-spec.md`: Even AI からは承認も停止もできず、承認・停止は家の画面の本人だけ）は変えない。

## しないこと
- 本番の家 BFF への配線（`server.ts`・`app.ts` は変えない）。even-g2-lab の adapter・lolice・Hermes の変更。配備。
- 門の有効化、principal `evenai` の権限の追加、停止・取り消しの権限。これらは家（kohako-home）で別に明示の承認を受けてから別票で行う。
- 票の判断（例: Amazon 実ページの確認の可否）・店の確認・注文の承認を Even から受けること。過去の発言を承認として使うこと。

## 方針
1. 「票の判断」と「ツール操作の承認」を分け、対象は後者（Hermes の 1 操作の一度だけ許可／拒否）だけにする。
2. 門 `bff/src/evenai-confirm/gate.ts`（家 BFF の中・モデルの外）:
   - 承認待ちの理由と実行内容の全文だけから固定の型で確認の文面を作り、乱数 4 桁の確認番号を 1 つ出す。眼鏡に出せない承認待ち（全文を出せない・120 文字超・理由なし・Even がもう待っていない など）には出さず、今と同じ固定文を返す。
   - Even の次の発言の全体が「承認＋番号」に一致したときだけ、先に「使った」と保存してから家と同じ `approve(once)` を 1 回呼ぶ。「拒否」は拒否。違う番号は 3 回で失効。その他の発言は家へ送らず文面を出し直す。
   - 番号は依頼・承認・表示内容の指紋に結び、メモリの中だけに持つ。期限 3 分、再起動・入れ直し・内容の変化・家の画面での操作で失効し、同じ承認待ちに出し直さない。
   - スイッチの既定は無効。無効なら今と同じ（固定文・発言はそのまま家へ）。
3. 模擬の家 `bff/src/evenai-confirm/mock-home.ts`: 承認待ち・家の画面の許可と拒否・別の会話の許可済み操作の排他・`approve` の失敗を、プロセスの中の関数で持つ。通信しない。
4. 未決事項は「仮の値 V1〜V6」として仕様に分けて書き、`CONFIRM_CONDITIONS` に置く。

## 仕様・モデル・試験
- 仕様に決まり 1〜14 と具体例 1〜21、状態の図、守れること・守れないことの表。
- Lean `bff/contract/evenai-confirm-model/`: 15 操作。許可は家の画面か有効な番号つきの発言だけ・無効なら Even からは何も起きない・番号は 1 回・失効は戻らない・承認の形の発言は家へ送られない・排他中は許可が届かない・許可と拒否の総数 ≤ 承認待ちの数、を全ての順序で証明。並び 108,480 本を `model-replay.test.ts` で実装に流す。
- 単体試験 `confirm.test.ts`: 具体例 1〜21（モデルが省いたもの: 文面・発言の整え方・番号の結び付け・保存の失敗・結果不明・ログ・本番から読み込まれないこと）。
- TLA+ は使わない: 試作の門は 1 プロセスの中で操作を 1 つずつ同期で行い、割り込みが無い。本番へ配線する時は、門の保存と家の `approve` の間に待ちが入り、家の画面の許可・Even の送り直しと交互に動きうるので、その時点で候補にする（性質: 1 つの承認待ちに「一度だけ許可」は高々 1 回）。
- CI: `.github/workflows/test-kohako-evenai-confirm-model.yml`（証明・公理・生成物の一致）。照合は BFF の Docker build 内の `npm test`。

## 確認
- `lean EvenaiConfirmModel.lean`、生成物の一致、`npm run typecheck`・`npm run check`・`npm test`（BFF 全体）。
- 門をわざと壊して、単体試験か再生試験が不一致を出すこと。
- 模擬の Even で 13 場面を通し、眼鏡に返る文字を書き出す（`/home/boxp/verification-artifacts/BOXP-1302/mock-e2e/`）。

## rollback
- 本番に配線していないので、PR を revert するだけ。
