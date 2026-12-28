# 添付枠の小モデル

現行仕様: vault `Projects/kohako-home/attachment-paste-spec.md` の BOXP-1270 未反映節。

| 規則 | Lean の定理 |
| --- | --- |
| 追加後も上限30件 | `add_bound` |
| 取消後も上限30件 | `cancel_bound` |
| 取消した識別子は残らない | `cancel_absent` |
| 30件なら追加しない | `add_full` |

`lean --run Model.lean > traces.txt` で生成する。3識別子に対する追加と取消の長さ4の全1296列を `reserveAttachment` と `cancelAttachment` に再生し、30件の境界と削除・再追加は別に検証する。モデルは同じ識別子の二重追加を無視するが、画面の各受付は別のオブジェクトとして扱う。形式・容量・非同期応答・送信・実際の同時実行はモデル外であり、別のテストで確認する。証明はモデル上の任意長の上限を示し、実装との照合は生成した範囲に限る。
