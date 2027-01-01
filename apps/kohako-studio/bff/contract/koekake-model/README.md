# 頼まれた時刻に一度だけ声をかける試行のモデル（BOXP-1568）

本人が家の通常会話ではっきり頼んだ時刻に、コハコが一度だけ声をかける試行について、登録・変更・取消・時計・受け取り・出す直前の確認・送り直しの順序の決まりを仕様から起こした Lean のモデルです。実装の写しではありません。
仕様は Obsidian の `Projects/kohako-home-koekake/spec.md`（spec_feature: `kohako-home-koekake`）の「決まり」。本番では `KOHAKO_KOEKAKE_START_AT` がある 7 日間だけ動きます。

## 仕様の規則と定理の対応

| 仕様の決まり | 定理 |
| --- | --- |
| 6・7 登録と変更は、これから先の、静音でない、期間の中の時刻だけ | `add_needs`・`safe_step`（`times`） |
| 7 3 件まで。同じ時刻は 1 件 | `safe_step`（`cap`）・`no_duplicate` |
| 7 期間が終わったら登録も声かけもない | `period_end` |
| 8 変更したら新しい時刻だけが残る。変えられなければ元のまま | `move_replaces` |
| 8・9 2 件以上ある時、どれか言わない変更・取消では何も変わらない | `ambiguous_keeps` |
| 9 取り消したら、次に頼まれるまで何も出ない（再起動・変更でも戻らない） | `cancelled_stays` |
| 9・12 どの言い方の取消でも、受け取り済みでまだ出していない声かけは出ない | `cancel_drops_held`・`cancelled_stays` |
| 12 受け取ったまま 10 分を過ぎたら出ない（モデルでは次の時計） | `held_expires` |
| 18 送り直しでは何も変わらない | `again_keeps` |
| 11 声をかけるのは、約束の時刻から 30 分以内・静音の外・期間の中だけ | `fetch_needs` |
| 11 どの順でも、声をかけた回数は登録した回数を超えない | `safe_step`（`once`）・`shown_le_added` |

`shown_le_added` は総数の不等式です。「同じ約束を二度出さない」そのものは、受け取った時に待ちから外れること（`step` の `fetch`）と、並びの照合・直接の試験で見ます。

## 実装との対応

- `bff/src/koekake/koekake.ts` の `observe`=`add`/`move`/`cancel`/`cancelOne`/`say`、`sweep`=`tick`、`peek`+`claim`+`confirm`=`fetch`、`peek`+`claim`=`take`、`confirm`=`put`、最後に登録した発言の送り直し=`again`、作り直し（保存から読み直し）=`restart`。
- `bff/src/koekake/model-replay.test.ts` が `cases.txt.gz` の並びを実装に流し、各並びの最後の結果・待っている約束・声をかけた回数を照合する。登録・変更・取消は、実際の日本語の発言で行う。
- 1 行: `始まり 期間の終わり 並び 最後の結果 今 待っている約束の時刻 声をかけた回数`。記号は a/b/c=15 分・1 時間・8 時間進む、P/Q/L=15 分・1 時間・8 時間後に頼む、V/W=30 分・9 時間後へ変える、C=全部取り消す、D=どれか言わずに取り消す、Z=別の発言、F=家が受け取ってすぐ出す、T=受け取るがまだ出さない、S=受け取り済みを確かめて出す、R=再起動、A=最後に登録した発言の送り直し。

3 つの主張は別です: 仕様が正しい / モデルの証明が成り立つ / 実装は、列挙した並び（6 か所から長さ 3〜4）の上でだけモデルと一致した。

## 検査と生成

```sh
lean KoekakeModel.lean                                   # 証明の検査
lean --run KoekakeModel.lean | gzip -n9 > cases.txt.gz   # 出来事の並びの生成
```

CI: `.github/workflows/test-kohako-koekake-model.yml`。照合は bff の unit test（Docker build 内）で常に走る。

## 省いたもの

- 本当の並行（BFF は 1 プロセスで、変更は 1 本の待ち行列を通る。だから TLA+ も使っていない）。保存の失敗。15 分より細かい時刻。
- 発言の読み分けと時刻の解釈、確認の続き、話題、通知との重なり、進行中の会話、返事への添え書き、60 分で消すこと、停止（決まり 21）。どれも `parse.test.ts`・`koekake.test.ts` で直接見る。
- 家の画面・Hermes・コハコの実際の返答。
