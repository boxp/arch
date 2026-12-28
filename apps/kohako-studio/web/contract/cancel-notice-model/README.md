# 録音取消の案内の順序（BOXP-1389）

「録音を取り消しました」の案内を、取消 `C`・録音開始 `R`・入力 `I`・エラー `E`・1 秒経過 `T` の直列イベントで表す。

| 規則 | 定理 |
|---|---|
| 最後の取消から 2 秒で消える | `visible_after_one`、`gone_after_two` |
| 入力・次の録音ですぐ消える | `input_dismisses`、`record_dismisses` |
| 時間切れ・入力で別の表示を消さない | `second_keeps_other`、`input_keeps_other` |

`lean Model.lean` で証明を検査し、`lean --run Model.lean > cases.txt` で長さ 5 の全列（3,125 列）を生成する。各行は列と、各操作の後の表示（`-` なし、`c` 取消案内、`o` 別の表示）。web のテストが全列を実装に再生する。1 秒より細かい時間、画面の配線、実際の録音はモデル外。実装との一致は列挙範囲に限る。
