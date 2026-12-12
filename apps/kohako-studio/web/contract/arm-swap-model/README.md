# 次世代コハコの腕の入替（K7 方式）の状態のモデル（BOXP-1179 段3b）

次世代モデル（`kohako-next-*`、演技 `acting: 'params'`）の大きな腕の姿勢替えについて、状態と出来事の順序の決まりを仕様から起こした Lean のモデルです。実装の写しではありません。
仕様は Obsidian の `Projects/kohako-openamika-ui/nextgen/nextgen-acting-spec.md`（spec_feature: `kohako-nextgen-acting`）の R7・R8 と「状態（腕の入替、K7 方式）」。

腕 1 本を、止まっている（姿勢 P）・下がり中（P を描きながら薄くし、0 で Q へ飛ばす）・上がり中（Q を描きながら濃くする）の 3 種の状態で表します。半周期 0.125 秒を 2 刻み（1 刻み 1/16 秒）にし、不透明度は 0・½・1。姿勢は大きな姿勢替えだけを扱うので 3 つ（a・b・c）で足ります。

## 仕様の規則と定理の対応

| 仕様の規則 | 定理 |
| --- | --- |
| R7「途中の姿勢を描かない」・状態図「描く姿勢が替わるのは不透明度が 0 の瞬間だけ」 | `pose_changes_only_at_zero` |
| 状態図「描く腕の姿勢は入替の前の姿勢か後の姿勢のどちらか」 | `drawn_req`・`drawn_tick` |
| R8「下がり中なら飛ばす先を新しい姿勢に替えて続ける」 | `down_retarget` |
| 0.25 秒で入れ替わる・R8「割り込みの順序によらず最後の要求の姿勢で止まる」 | `settles`・`last_request_wins` |

## 実装との対応

- `web/src/live2d/arm-swap.ts` の `armRequest`・`armTick` がモデルの `step`（`.req`・`.tick`）。`ArmSwap.phase` の idle・down・up がモデルの idle・down・up、`opacity` が不透明度、`shown` が描く姿勢、`target` が飛ばす先。
- `web/src/live2d/arm-swap.test.ts` の「Lean モデルの全ての並び」が `cases.txt`（要求 3 種＋刻みの長さ 6 までの全ての並び 5,460 本、止まっている a から）を 1/16 秒刻みで流し、各出来事のあとの描く姿勢と不透明度、最後の飛ばす先を照合する。
- `cases.txt` の 1 行: `並び 各出来事のあとの「描く姿勢:不透明度(0/1/2)」 最後の飛ばす先`。記号は A・B・C = 姿勢 a・b・c の要求、t = 1/16 秒。

3 つの主張は別です: 仕様が正しい / モデルの証明が成り立つ / 実装（`arm-swap.ts`）は、列挙した並びの上でだけモデルと一致した。

## 検査と生成

```sh
lean ArmSwapModel.lean                     # 証明の検査（Lean 4.36.0、sorry なし、公理は propext だけ）
lean --run ArmSwapModel.lean > cases.txt   # 操作の並びの生成
```

CI は照合（web の unit test、Docker build 内）だけを回します。証明の検査は CI 定義を変えないため手元の `lean` で行い、PR 本文に結果を書きます。

## 省いたもの

- 1/16 秒以外の刻み（実際の描画の刻みは不揃い）・浮動小数の丸め。境目を越えた余りの時間は次の区間へ持ち越さない（実装も同じ）。
- 小さな動き（肩の差 0.3rad 未満で手の形が同じ）の補間と `?arms=continuous`。どちらも入替の外で、`nextgen-acting.test.ts` が仕様の例から確かめる。
- 左右 2 本の組（左右は別々の同じ機械）、身振りの時刻表、腕の層の不透明度を描画へ掛ける配線（`nextgen-acting.ts` と描画での確認が受け持つ）。
- TLA+ は使わない: 演技はブラウザの 1 本の描画ループで 1 フレームずつ順に処理され、交互実行・再送・順不同の到着が無い。割り込みの順序は Lean の列挙で足りる。
