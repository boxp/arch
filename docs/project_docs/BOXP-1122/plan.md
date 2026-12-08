# BOXP-1122 着座時の膝修正を通常の家へ反映する

## 背景
- 試作候補 `seat-knee-7475fd4`（タグ `kohako-studio-candidate/seat-knee-7475fd4`）と修正前後の比較動画 6 本を候補一覧へ配備済み（#16390, #16392）。
- 2026-12-08 に本人が選択肢 1（通常の kohako-home へ採用）を返信（CD-02）。

## 計画
1. 候補コミット 7475fd435 を最新 main へ cherry-pick（`live2d/seat.ts`・`gesture.ts`・`seat.test.ts` の 3 ファイル。素材ファイルは不変）。
2. `candidates.json` の候補の状態を「本人採用（通常版へ）」へ更新。
3. 通常 CI・必須レビューの通過後に merge → `build-kohako-studio-image` 配備 → 配備後の実描画で膝の露出 0px と S8.4/S8.9/S8.10 の回帰なしを確認。
4. vault の seat-spec S8.11 を「通常の家に入った」へ更新。

## 戻し先
- 反映前の通常の家: image `ghcr.io/boxp/arch/kohako-studio-web:sha-61d2ac0`（main `61d2ac06`）。
- 戻す時はこの PR の squash コミットを `git revert` する（素材は不変なのでコードの revert だけで戻る）。

## 対象外
- 追加素材の生成・元素材の書き換え（CD-02 承認外）。
