# 「最後に分かっている位置」の共有の状態のモデル（BOXP-1198）

家の BFF が持つ本人用の位置 1 件と、共有の状態（`unset`／`on`／`off`）・一度でも明示 OFF したか（`everOff`）・合い札・最新 1 件の決まりを、仕様から起こした Lean のモデルです。実装の写しではありません。
仕様は Obsidian の `Projects/kohako-home/location-spec.md`（spec_feature: `kohako-home-location`）の「決まり」B・C。

モデルの状態は、共有の状態・`everOff`・今の合い札の番号（0 = 無し）・次に発行する番号・保存中の位置の取得時刻（無し = `-`）。
操作は、明示 ON・明示 OFF・移行（旧設定 ON の端末）・合い札 k で取得時刻 t の位置を送る・合い札 k で取得失敗を送る・再起動・壊れたファイルでの再起動。

## 仕様の規則と定理の対応

| 仕様の規則 | 定理 |
| --- | --- |
| C: ON でなければ値も合い札も無い、OFF なら everOff（どの操作の後も） | `good_init`・`good_step`・`good_run`（`Good`） |
| (d) OFF の間は値が無い | `off_no_value` |
| (a)(c) 明示 OFF の後は、明示 ON まで ON にならず値も入らない（移行・更新・再起動・壊れたファイルを含む） | `off_until_on`（`closed_step`・`closed_run`） |
| (b) 自動（移行）で ON になるのは `unset` かつ `everOff` 偽からだけ | `migrate_on_only_from_unset` |
| (c) `everOff` は戻らない／`everOff` なら移行は何も変えずに断る | `everOff_sticky`・`migrate_refused_after_off` |
| (e) 今の合い札でない更新・失敗の報告は何も変えずに 409 | `stale_token_refused` |
| (e) ON にし直した合い札は、それまでのどの合い札とも違う | `reissue_is_new` |
| (f) 保存中の取得時刻は減らない、受理されたら送った時刻 | `latest_only`・`applied_stores` |

## 実装との対応

- `bff/src/location-share.ts` の `createLocationStore` の `setSharing(true|false)`・`migrate`・`update`（位置／失敗）がモデルの `on`・`off`・`migrate`・`upd`・`fail`。再起動は同じ保存先で store を作り直す。壊れたファイルは保存先に壊れた中身を書いてから作り直す。
- `bff/src/location-share.test.ts` の「モデルの並び」のテストが、`cases.txt`（11 種の操作の、長さ 4 までの全ての並び 16,104 本）を実装に流し、各操作の結果と、並びの後の状態を照合する。合い札の番号 k は「k 番目に返された合い札の文字列」（まだ無ければ推測できない別の文字列）に、取得時刻 t は基準時刻 + t 秒に置き換える。
- `cases.txt` の 1 行: `並び 各操作の結果 共有 everOff 合い札の番号 取得時刻`。並びの記号は N=明示 ON、F=明示 OFF、M=移行、Ukt=合い札 k・取得時刻 t の位置、Ek=合い札 k の取得失敗、R=再起動、C=壊れたファイルで再起動。結果は tokN（合い札 N を返した）／off／sharing_off／applied／ignored／failed／ok。

3 つの主張は別です: 仕様が正しい / モデルの証明が成り立つ / 実装は、列挙した並びの上でだけモデルと一致した。

## 検査と生成

```sh
lean LocationModel.lean                     # 証明の検査
lean --run LocationModel.lean > cases.txt   # 操作の並びの生成
```

CI: `.github/workflows/test-kohako-location-model.yml`（証明・sorry/公理なし・`cases.txt` が生成結果と同じ）。照合は bff の unit test（Docker build 内）で常に走る。

## 省いたもの

- 位置の値そのもの（緯度・経度・精度）。取得時刻だけで「最新 1 件」を表す。値の形・範囲の検査（400）は unit test。
- 取得失敗の中身（理由・時刻）と、失敗の印が新しい位置で消えること。結果（failed／sharing_off）だけを照合する。
- 時計（2 分超未来の 400）、ファイルの書き込みの失敗（503）、Hermes への送信（家の BFF と plugin の 2 process の間は lolice の TLA+ `tests/hermes-agent/location-sync-tla/` が受け持つ）。
- 本当の並行。実装は 1 つの入れ物について操作を 1 本の待ち行列で 1 つずつ行う。BFF が 2 つ動くことは覆わない。
- 検証用（verifier）の入れ物。同じ store を別のファイルで使うだけなので、モデルは 1 つ。
- 画面側（測位・表示・お知らせ）。web の unit test と本人の実機確認。
