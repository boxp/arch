# 更新の門の割り込みのモデル（BOXP-1547、TLA+）

実行器（Task Board runner）・門の Pod・Argo CD は別々に動き、実行器はどこでも落ちる。
その全部の割り込みで、「更新がいつか必ず入る」と「実行器が門を開けた後に始めた回が切れない」を TLC で調べる。

- 仕様の正本: Obsidian vault の `Projects/codex-workspace-restart/spec.md`（R8・R11・R12・R14）
- 実行器の 1 回の判断の細かい決まりは [../rollout-gate-model/](../rollout-gate-model/README.md)（Lean）が見る。

## 性質

| 性質 | 意味 |
|---|---|
| `NoRunCutByOpening` | 実行器が開けた更新は、開けた後に始めた回を切らない。上限の前に切れ目で開けたなら、回を 1 本も切らない |
| `NeverAloneWhileSteady` | 実行器がずっと動いていれば、門が自分で開く事は無い |
| `EveryUpdateGoesIn` | 待っている更新は、いつか必ず入る。実行器が落ちたままでも、回が終わらなくても、新しい画像が来続けても |
| `StartsComeBack` | 開けた後の開始止めは、いつか必ず解ける |

## 結果（`expected.tsv`）

決めたとおりの版（`spec`）では 4 つとも成り立つ。決まりを 1 つ外すと、対応する性質が破れる。

| 外した決まり | 破れる性質 |
|---|---|
| 門が自分で開く（R11） | `EveryUpdateGoesIn` `StartsComeBack` |
| 上限で必ず開ける（R8） | `EveryUpdateGoesIn` |
| 待ち時間を数え直さない（R12） | `EveryUpdateGoesIn` |
| 開けたら新しい回を始めない（R14） | `NoRunCutByOpening` |
| 先に記録し、それから開ける（R14） | `NoRunCutByOpening` |
| 門の待つ長さが、見回り 1 回より長い | `NeverAloneWhileSteady` |

## 何を見て、何を見ないか

- TLA+（ここ）: 実行器・門・Argo CD の割り込み。実行器が記録と合図の間で落ちる、落ちたまま戻らない、落ちて戻るのを繰り返す。
- Lean: 実行器の 1 回の判断の全部の決まりと、実装への照合。
- 実装の試験: 応答の読み取り、門への合図、見回りの中の順番、門の台本。
- 本物の Argo CD v3.6.7: 隔離した kind に本番の Application の CRD を当てて確かめた（`docs/project_docs/BOXP-1547/plan.md`）。

モデルの限界:

- 時間は粗い目盛りで進む。1 時間・3 時間の段は無く、上限の前は「0 本の時だけ開ける」とする。
- 見回りの途中では時間は進まない（途中で 5 分以上止まる実行器は扱わない）。時間は必ず進むとする（強い公平性）。
- Argo CD は、門が開いたらいつかは Pod を替えるとする。同期の失敗は、門が譲る時だけを扱う。譲ると、同じ版で決まった回数だけやり直し（`Retries`。本番は 5 回）、使い切ると最新の版で始まる。
- 待っている変更が取り消される場合（R12 の後半）は扱わない。入らなくてよい更新なので、上の性質の外にある。Lean と試験と kind で見る。
- 実装との照合はしない。`Look`・`Note`・`Send`・`Start` が `observe-rollout-gate!` と `tick!` の順番に対応する事は、人が読んで確かめる。

## 動かし方

```sh
../tla-lock-model/run-tlc.sh --fetch DIR        # tla2tools.jar v1.7.4
JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh small         # 7 版・約 1 分半
JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh small spec    # 1 版だけ
```

`small` は待ち時間の上限 3・開始止め 2・回 1 本・やり直し 1 回、`large` は 4・3・2 本・2 回。必須 CI には載せていない。
