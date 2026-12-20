# home 字幕の順序（BOXP-1336）

仕様の録音世代・途中表示・確定を、直列イベントとして表す。取消は世代を無効化し、旧世代の途中・確定は `stalePartial`・`staleFinal` で表す。`partial_only_recording`、`final_only_finalizing`、`stale_partial`、`stale_final` が表示・追記と遅着破棄の性質を検査する。

`lean Model.lean` で証明を検査し、`lean --run Model.lean > cases.txt` で7種類の長さ4の列を生成する。web のテストは全生成列を `captionStep` に再生する。通信・時間・画面配線はモデル外であり、別の模擬テストで検査する。実装との一致は列挙範囲に限る。
