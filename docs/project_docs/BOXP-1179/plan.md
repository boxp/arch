# BOXP-1179 段2 リグ: kohako-next-v1 の入口（計画）

方針正本: vault `Projects/kohako-openamika-ui/nextgen-model-policy-1177.md` §6.3（第 3 版）。段1 は Neon の BOXP-1195 で合格（必須修正 0）。

## 目的

素材正本（`parts-v15/m1`、部品 PNG 一式）から次世代モデル `kohako-next-v1` の p2lrt を 1 回で組む入口を作る。v1→v11r の差分の積み重ねは使わない。

## 進め方

1. `apps/kohako-studio/rig/kohako-next-v1/`: `parts.json`（層の順・タグ・役割）→ `create_layout.py`（psd2live レイアウト）→ `build.py`（psd2live MCP で legacy-standard 生成＋自前のキー）→ `build.sh`（Docker で再現、p2lrt を書き出す）。
2. 顔と頭から先に組み、10 等分の一覧で自分で確かめる（頭 ±30/±20、まばたき、口）。その後に体・腕（関節）・脚、髪の房ごとの物理、目口の差分（閉じ目・笑い目・驚き目・母音・表情）、手の形。
3. `rigModels` に `candidate` で登録（`LATEST_MODEL_ID` は `kohako-full-v11r` のまま、通常版の見え方は変えない）。
4. Neon の段2監修票（C2〜C4・D1・D3・B6 の材料: 10 等分の一覧、関節の拡大、急な振りの 4x/8x スロー）。

## 守ること

- 画像素材はリポジトリに入れない（入力は sha256 で照合）。画像生成はしない。
- 通常版（`kohako-full-v11r`、家・Studio の既定）を変えない。演技層のモデル別設定への分離は段3 で仕様先行。
- このディレクトリはビルドの入口だけで、Web の振る舞いは変えない（仕様先行・Lean の対象外: 新しい振る舞いの追加なし。段3 の演技層の分離で仕様ノート→試験→実装を行う）。TLA+ も不要（並行・再試行の状態機械がない）。
