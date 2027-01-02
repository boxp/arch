# 結果を返し終えた run の反映の続きのモデル（BOXP-1553、TLA+）

run が結果を返した後、runner は盤への書込みの間のどこでも止まる。次の runner が続ける時に、
「作業をもう一度走らせない」「2 度反映しない」「黙って止まらない」が、止まる場所と本人の操作の全部の順番で守られるかを TLC で調べる。

- 仕様の正本: Obsidian vault の `Projects/task-board-assignment-integrity/spec.md`「結果を返し終えた run の反映の続き」（R1〜R5）

## 性質

| 性質 | 意味 |
|---|---|
| `NoRerun` | 本人がカードを動かすか、未受領の TODO で担当へ戻した時のほかは、AI は動かない |
| `MovedOnce` | 1 つの結果で盤を動かすのは 1 回だけ |
| `OwnerKept` | 本人の新しい rev に上書きしない |
| `Settles` | いつかは、反映・保留の知らせ・本人の操作・担当へ戻す、のどれかに着く |

## 結果（`expected-small.tsv` = `expected-large.tsv`。期待値は TLC を動かす前に書いた）

決めたとおりの版（`spec`）では 4 つとも成り立つ。決まりを 1 つ外すと、対応する性質が破れる。

| 版 | 外した決まり | 破れる性質 |
|---|---|---|
| `old-silent-hold` | 続き（R1・R2）と知らせ（R4）。BOXP-1553 より前の動き | `Settles` |
| `bad-no-notify` | 決められない保留の知らせ（R4） | `Settles` |
| `bad-write-first` | 書く前に行き先を記録する（R3） | `Settles`（カードは動いたのに、本人へ知らせが出ない） |
| `bad-no-rev-check` | 本人の新しい rev を見る（R1・T4） | `OwnerKept` |

`small` は停止 2 回・本人の操作 2 回（8,026 状態）、`large` は 4 回・3 回（41,620 状態）。

## 何を見て、何を見ないか

- TLA+（ここ）: 書込みの間の停止と復帰、本人の操作の割り込み。
- 実装の試験（`../task-board-returned-result-test.bb`）: R1 の判定の表と、**本物の runner を書込み 1 回ごとに止める**総当たり（止めるのは 1 回と、続けて 2 回）。期待値は仕様から書いた。
- Lean は使わない。R1 は入力から答えが決まる判定で、表の試験で足りる。

モデルの限界:

- カードと票の本人の更新は同時に届くとする（片方だけ届く間は、R1 が待つ。表の試験の対象外）。
- `waiting` の行き先は待機記録にあるが、`done`・`blocked` と同じ 1 つの記録として扱う。
- 実装との照合はしない。同時に動く 2 つの runner と Obsidian Sync の遅れは、モデルも試験も見ていない。
- 再開時確認だけの lock（run ではない）の後始末は、モデルに無い。2 回続けて止める試験がそこの穴を見つけた。

## 動かし方

```sh
../tla-lock-model/run-tlc.sh --fetch DIR        # tla2tools.jar v1.7.4
JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh small   # 約 20 秒
```

必須 CI には載せていない。
