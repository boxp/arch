# 自分から話しかける試行のモデル（BOXP-1326・BOXP-1474）

家のコハコが期間を決めて（BOXP-1474 は 72 時間）自分から声をかける試行について、判定・待ち・出す・停止・記録拒否の順序の決まりを仕様から起こした Lean のモデルです。実装の写しではありません。
仕様は Obsidian の `Projects/kohako-home-proactive-talk/spec.md`（spec_feature: `kohako-home-talk`）の「決まり」。

## 仕様の規則と定理の対応

| 仕様の決まり | 定理 |
| --- | --- |
| 1 期間の外では判定も出すこともない。開始は動かない | `period_end`・`start_fixed` |
| 4 記録・再言及を拒否した日のうちは、待ちも控えも無く、後から普通の発言があっても判定しない | `safe_step`（`refused_empty`）・`refused_no_judge` |
| 5 通常の判定は 1 日 1 回、夕方の判定も 1 日 1 回まで（再起動しても） | `no_second_normal`・`no_second_evening`・`no_third_judge`・`judge_records`・`judged_only_judge` |
| 5 夕方の判定は、控えがあり、17〜21 時で、今日の通常の判定から 2 時間以上、今日まだ出していない時だけ | `evening_needs`・`no_hold_no_second` |
| 6 判定の間に本人が話したら話しかけない | `spoke_no_talk` |
| 9 出すのは期間内・停止なし・静音の外・その日 1 回目・前から 6 時間以上・期限内・本人の発言から 30 分以上の時だけ | `show_needs`・`no_second_show`・`shown_only_fetch` |
| 11 本人が話したら待ちを取り下げる | `speech_drops` |
| 15 止まっている間、待ちも控えも無い | `safe_step`（`stopped_empty`） |

## 実装との対応

- `bff/src/talk.ts` の `material`=`judge`、`decide`=`talk`/`hold`、`claim`=`fetch`、`observe`=`msg`/`refuse`/`stop`/`resume`、作り直し（保存から読み直し）=`restart`。
- `bff/src/talk.test.ts` が `cases.txt.gz` の並びを実装に流し、各並びの最後の結果と状態を照合する。
- 1 行: `開始 並び 最後の結果 今 停止 控え 通常の判定の時刻 夕方の判定の時刻 待ちの期限 最後に出した時刻`。記号は a/b/c=30 分・4 時間・12 時間進む、M=発言、X=記録拒否、S=停止、U=再開、J=材料を渡す、T/H=返事（話しかける・控える）、F=家が受け取る、R=再起動。

3 つの主張は別です: 仕様が正しい / モデルの証明が成り立つ / 実装は、列挙した並び（9 か所の途中から長さ 4〜5）の上でだけモデルと一致した。

## 検査と生成

```sh
lean TalkModel.lean                                   # 証明の検査
lean --run TalkModel.lean | gzip -n9 > cases.txt.gz   # 出来事の並びの生成
```

CI: `.github/workflows/test-kohako-talk-model.yml`。照合は bff の unit test（Docker build 内）で常に走る。

## 省いたもの

- 本当の並行（BFF は 1 プロセスで、変更は 1 本の待ち行列を通る。だから TLA+ も使っていない）。保存の失敗。30 分より細かい時刻（返事の 10 分の期限は「同じ時刻」で近似）。
- 会話の中身で決まること（除外・語の照合・文の形・同じ話題・通知との重なり）、進行中の会話、返事への添え書き、30 日の削除、前の試行の控えを使わないこと、機会のログ。どれも直接の unit test で見る。
