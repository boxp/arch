# Codex Cron の中断と再実行の TLA+ モデル (BOXP-1228)

仕様の正本は vault の `Projects/codex-cron-recovery/spec.md`。1 つの job について、予定・起動時の回復・手動 run・
正常終了・scheduler コンテナ / Pod の再起動の交互実行を、小さい上限の範囲で TLC が全て調べる。

| 性質 | 意味 |
|---|---|
| `NoOverlap` | 同じ job の run が同時に動かない |
| `AtMostOneRerun` | 1 回の予定につき再実行は高々 1 回 |
| `NoFalseInterrupt` | 動いている run を中断と記録しない |
| `EventuallyRecorded` | どの run にもいずれ summary が付く |

`expected.tsv` は実装の版 (`impl`) と、決まりを 1 つ外した版 (`bad-*`) の期待結果。`bad-start-first` は
「一番新しい run だけ」の決まりが残っているので 4 性質とも成り立つ。

- small（予定 2・手動 1・再起動 2）: 全 20 件が `expected.tsv` と一致（`impl` は 1,287 状態）。
- large（予定 3・手動 2・再起動 3）: `impl` の `NoOverlap` と `AtMostOneRerun` だけ確認（31,381 状態）。残りは未実行。

含めていないもの: 再実行の時間の窓、`:superseded` / 無効な job の判定（判定表のテストで見る）、runner だけが
落ちて agent が生き残る場合、ファイルの消失。証明するのはモデルであり、実装の一致は
`../codex-cron-recovery-test.sh` が実際の process で確かめる範囲に限る。

実行方法は `run-tlc.sh` の冒頭を見る。1 process で最大 1 GiB の heap を使う。Task Board runner のコンテナでは
ほかの run と CPU・メモリを分け合うので、`TLC_JOBS=1` と `nice` を付ける。CI の必須 check ではない。
