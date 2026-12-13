# BOXP-1222 凍結済みのコハコ次世代モデルを Web プレビューに置く（計画）

## 目的

BOXP-1179 で段3 まで作って凍結した次世代モデル `kohako-next-v1`（rig-draft18、p2lrt sha256 `72fc1214…`）を、本人がブラウザで開いて確かめられるようにする。本人承認（kohako-home 経由、2026-12-13）で、閲覧に必要な配信用モデルの公開はこのプレビューに限り可。

## やること

1. 仕様（vault `Projects/kohako-openamika-ui/nextgen/rig-model-registry-spec.md`）に R6a（凍結版プレビューの例外）を追加。
2. `apps/kohako-studio/ci/private-models-guard.sh` に sha256 固定の許可リスト `ci/private-models-allowed.sha256` を足す（パスと中身の組だけ通す）。試験 `private-models-guard.test.sh` に R6a の例を追加し、失敗を見てから実装。
3. `web/public/kohako/live2d/kohako/kohako-next-v1.p2lrt`（rig-draft18 そのもの、1 ファイル）を追加。`.gitignore` はこの 1 ファイルだけ戻す。
4. `rigModels` の `kohako-next-v1` の説明文を凍結版・既知の破綻に更新（`privateRig`・既定 v11r・選択欄の決まりは不変）。
5. 通常の CI・レビュー・配備のあと、クラスタ内 Service で `/kohako/live2d.html?model=kohako-next-v1&acting=1` と `/kohako/home.html?model=kohako-next-v1` を実ブラウザで開き、モデルの読込・表情・身振りを確かめる。既定の家（v11r）が変わっていないことも確かめる。

## やらないこと

モデルの再制作・修正、Neon 追加監修、通常版の既定変更、片付け・削除。目印色の版・部品画像・レイアウト・psd2live・動画・原画・作業記録の公開。Cloudflare・権限の設定追加（既存の Access の内側の配信経路をそのまま使う）。

## Lean / TLA+

R6a は入力（追跡ファイルの一覧・許可リスト・中身）に対して通す/止めるを返すだけの関数で、状態や順序が無いため Lean・TLA+ は使わず、仕様の例から作った直接の試験で確かめる。
