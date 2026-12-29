# BOXP-1510: 実行中の Task Board run を Langfuse で随時追えるようにする

現行仕様は vault の `Projects/langfuse-observability/live-progress-spec.md`。

## 変更前

- 送信役は終了した run だけを 1 回送る。実行中は Langfuse に何も出ない。
- `summary.edn` に終了時刻が入らない `interrupted` の run は、一度も送られない（手元に 905 件）。

## やること

1. arch: `langfuse_exporter.bb` に `watch` を足す。約 15 秒ごとに実行中の run を読み、変わった観測だけを同じ ID・同じ開始時刻で送る。終了後は従来どおり全体を送り直し、これを最終版とする。
2. lolice: sidecar の起動を `once` から `watch` に替え、CPU の上限を上げる。1 の image が配備されてから入れる。
3. 配備後、実行中の run を MCP と UI で複数回見て、遅れ・終了後の一致・合成の秘密が出ないことを確かめる。

1 だけを配備した時点では、途中経過はまだ送られない（`once` は終了した run と中断した run だけ）。

## 決めたこと

- **置き換えで送る。** Langfuse 4 の `events_full` / `events_core` は `ReplacingMergeTree` で、鍵は project・開始時刻・trace・span。同じ鍵の新しい行が残る。
- **メモリに持つのは `watch` の間だけ。** 129MB のログを持つ run を含む 2 run で、初回 23 秒・2 回目以降 1 秒未満・最大メモリ 232MB（2026-12-29 実測、CPU 制限なし）。伏せる前の本文が鍵になるので、ディスクには書かない。
- **Lean と TLA+ は使わない。** 送信役は 1 process で交互実行がなく、正しい結果は「最終版だけを送った場合と同じ」の 1 行で言える。それを正解として、記録・送信・途中終了・送信失敗の 5 手までの並びを実装に流す。実際の同時実行と Langfuse 側の処理順は対象外で、後者は未送信の途中経過を最終版の前に捨てることと、終了から 60 秒待つことで避ける。

## 戻し方

lolice の起動を `once` に戻す。途中経過が止まり、終了後の記録だけになる。
