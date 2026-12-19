# EvenaiParity.tla（BOXP-1309）

Even AI から番号なしで「承認」「拒否」と言った時、adapter（even-g2-lab `apps/kohako-bff/src/evenAi.ts`）がどの承認待ちに効かせるか（対象の照合、差B）の TLA+ 模型。
仕様: vault `Projects/kohako-even-g2/custom-agent-spec.md` の「家と同じ権限（BOXP-1309）」決まり 5。

## 確かめる性質
- `OnlySeenTarget`: Even からの承認は、本人がその承認待ちを目にした後に、それを指して言った発言でだけ起きる（影の変数 `lastSeen` と発言の `basis` で照合）。
- `OneUsePerShow`: 1 つの承認待ちへ adapter が `POST approvals` を送るのは 1 回まで。

## 版（expected.tsv は TLC を動かす前に仕様から書いた）
| 版 | 違い | 期待 |
|---|---|---|
| impl | 書き終えた時だけ `shown` を置く・受けた発言で取り出して空にする・書き終えて 3 秒未満の発言には使わない | 両方 ok |
| show-at-start | 書き始めで `shown` を置く | OnlySeenTarget が破れる |
| no-consume | 取り出しても空にしない | 両方破れる |
| no-read-guard | 3 秒の待ちなし | OnlySeenTarget が破れる（書き終えた直後の送り直し） |

大きさ: 承認待ち 3・本人の発言 3・送り直し 2、全状態（impl は 2728 状態）。手元 TLC v1.7.4 で約 8 秒。

## 模型に入れた前提（実装では確かめられない。実機で確かめる）
- Even App は応答を待つ発言を同時に 1 つしか持たない（送り直しはその発言の応答待ちとして扱う）。最初の版ではこれを入れておらず、TLC が「本人が表示を見る前に言った発言が、表示を書き終えて 3 秒以上たってから届く」反例を出した。この並びは Even App が前の応答を待たずに次の発言を送る時だけ起きる。
- 書き終えた直後に Even App が待ちきれず送り直す発言は、3 秒たつ前に届く。

## 省くもの
- HTTP の書き終え（`finish`）が本人の目に届いたこと（TCP で送り出した所まで）。音声認識の誤り。
- 家 BFF の承認の期限・会話をまたぐ排他（BOXP-1074 の Lean 模型 `evenai-split-model` の範囲）。「承認待ち」は家 BFF で 1 つずつ立ち、家の先押し・期限切れで消える、とだけ置く。
- 停止（`requests/{id}/cancel`）。停止は承認待ちの id を使わず、依頼を止めるだけなので照合の性質に入らない（unit test で確かめる）。
- 実装との自動照合（並びの対応は adapter の unit test 名で示す）。

## 走らせ方
```
./run-tlc.sh --fetch DIR
JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh
```
