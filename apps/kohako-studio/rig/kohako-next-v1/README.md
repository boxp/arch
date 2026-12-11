# kohako-next-v1（BOXP-1179 段2・作業中）

次世代モデルのリグを、段1 の素材正本（部品 PNG の一式）から **1 回で組む入口**。v1→v11r の差分の積み重ねは使わない（方針 BOXP-1177 §6.3）。画像生成は使わず、画像素材はリポジトリに入れない。

```sh
PARTS=/home/boxp/verification-artifacts/BOXP-1179/stage1/parts-v15/m1 \
OUT=/absolute/path/to/output \
P2L=/path/to/psd2live \
GRADLE_CACHE=/path/to/gradle-cache \
./apps/kohako-studio/rig/kohako-next-v1/build.sh
```

- `PARTS`: 段1 で Neon の監修（BOXP-1195）に合格した `parts-v15/m1`。原画 1536×2752 の座標に置いた全面 PNG。使う 74 枚の SHA-256 を `parts.sha256` で照合する。
- `P2L`: psd2live の commit `6fe868a20c7bf12586fa8ce0a05982f099faa865`（v11r と同じ。パッチなし）。
- 出力: `OUT/layout`（psd2live のレイアウト）と `OUT/out/kohako-next-v1.p2lrt`。`OUT/layout` と `OUT/out` は再生成時に消える。

## 中身

| ファイル | 役割 |
|---|---|
| `parts.json` | 層の順（奥→手前）、psd2live のタグ（部位・左右）、部位内の役割、中立で見えない差分の印 |
| `parts.sha256` | 入力の照合 |
| `create_layout.py` | 部品を外接矩形で切り出してレイアウトにする。キャンバスは v11r と同じ 1143×2048、部品は原画の画素のまま（1 キャンバス単位あたり約 1.344 画素）。 |
| `build.py` | psd2live MCP でリグを生成する（legacy-standard）。口は段1 の差分を不透明度のキーで切り替える。 |

### 部品名の左右

段1 の部品名は、腕（`arm*`）だけキャラクター基準（`armL` = 画面右 = キャラの左）、それ以外は画面基準（`eyeL` = 画面左 = キャラの右）。psd2live のタグはキャラクター基準なので、`parts.json` で読み替えている。

### レイアウトで行う処理（中立の見え方を変えない）

1. **顔の肌を 1 枚にする**: `head-base`・`head-face`・まぶたの下地・口の下地・下まぶたの肌を 1 枚の `face` に重ねる。psd2live は顔の細部を顔の肌で切り抜くため、穴のある顔だと細部が消える。順番の都合で、三つ編みの下地との重なりの 6 画素（顔の縁、最大差 115）だけ中立が段1 と変わる。
2. **透明画素の色埋め**: 透明画素の RGB を隣の不透明色で埋める（テクスチャの補間で白がにじまない）。
3. **継ぎ目の重なり**: 切り口が突き合わせ（重なり 0）の部品は、網目とテクスチャの補間で継ぎ目が線状に透ける（肩の高さの後ろ髪など）。各部品を、中立で手前の部品が不透明に覆っている所へだけ 3 画素広げる。

## 未完（段2 の続き）

- 頭の左右 ±30 の端で、桜の髪飾りの縁・あごの横・耳の前に下が透ける。
- 腕の関節、手の形の差分、母音と表情の口、閉じ目・笑い目・驚き目の差分、髪の房ごとの物理。
- `rigModels` への `candidate` 登録（`LATEST_MODEL_ID` は `kohako-full-v11r` のまま）。
