# BOXP-1367 停止の同一性

正本は vault の `Projects/task-board-events/spec.md`「停止の重複判定」。A と B は別の run、runner と盤面差分がそれぞれ観測する。Lean は直列の観測だけを扱う。

| 仕様 | Lean の定理 |
|---|---|
| 1. 別の停止を両方記録する | `distinct` |
| 2. 再試行で増えない | `retry` |
| 2. 観測順序で結果が変わらない | `order` |
| 2. 同じ停止を両経路で一つと扱う | `bothObservers` |

`Stop.lean` が生成する長さ 1〜3 の全 84 列に限り、実装の記録数を照合する。CI の task-board-events-test.sh は生成済みの cases.txt を使う。規則 3 の旧 event・Done・Waiting と時間経過は個別に試験する。規則 4 の配送はモデル外。`concurrent.sh` は別プロセスで 25 回競合させる。

```sh
m=tests/codex-workspace/event-stop-model
lean --run "$m/Stop.lean" > "$RUN_TMP/cases.txt"
cmp "$RUN_TMP/cases.txt" "$m/cases.txt"
TMPDIR="$RUN_TMP" bb "$m/replay.bb"
TMPDIR="$RUN_TMP" bash "$m/concurrent.sh"
```

`StopLock.tla` は同一停止 A の 2 観測と別停止 B を、取得・照合・記録・解放・停止再試行に分けて全順序探索する。`-deadlock` は全参加者終了の正常終端を許す。TLC 1.8.0 と Java 17 で、モデルを一時ディレクトリにコピーし以下を実行する。

```sh
cd "$RUN_TMP"
java -Djava.io.tmpdir="$RUN_TMP" -cp "$TLA2TOOLS_JAR" tlc2.TLC -deadlock -workers 1 -metadir "$RUN_TMP/states" StopLock.tla
```

モデルは同一性が既知で、書かれた event または対応記録が保持される前提。実際のファイル移動、epoch 同期、古い event の曖昧な同一性や配送はモデル外。OS ロック・atomic move が正常に機能することも前提とする。
