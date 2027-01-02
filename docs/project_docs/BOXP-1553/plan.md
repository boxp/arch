# BOXP-1553: 結果を返した直後に Pod が替わっても、結果を反映する

仕様の正本は Obsidian vault の `Projects/task-board-assignment-integrity/spec.md`「結果を返し終えた run の反映の続き」（R1〜R5）。

## 直す物

run が `waiting`・`blocked`・`done` を返した後、盤へ反映する前に Pod が替わると、In Progress の保留のまま人が気づくまで止まった（BOXP-923: 136 時間、BOXP-1449: 29 時間）。

## やり方

1. 次の runner が、残った `last-message.md` を、同じ run id で普段の終了処理に渡す（`runner/18-returned-result.bb`、`process-card-inner!` の `:returned-result`）。AI・作業場所・新しい run は作らない。
2. 続けるのは、開始記録が残り、担当と rev が開始時のままで、最終出力が最後まで残っている時だけ（`returned-result-step`）。
3. 担当が返した Blocked も、Done と同じく、書く前に遷移記録へ行き先を残す。途中で止まっても、次の runner が同じ rev で書き終える。Done と Waiting も、Notes・run の記録・知らせまで書き終える。
4. 決められない時は、今までどおり保留にして、本人へ 1 度知らせる。

## 確かめ方

- TLA+: `tests/codex-workspace/tla-returned-result-model/`
- 試験: `tests/codex-workspace/task-board-returned-result-test.bb`（直す前の runner で失敗する事を先に見た）

## 反映の後

本番で結果の直後に切れるのはまれ（全期間で 2 件）なので、わざと起こさない。反映した版で runner が普段どおり動く事と、保留の一覧に新しい滞留が無い事を見る。

戻し方: この PR を revert する。遷移記録に残る新しい形（`:kind :blocked`・`:done-final`・`:copies`）は、前の版も「行き先」として書き終えられる。
