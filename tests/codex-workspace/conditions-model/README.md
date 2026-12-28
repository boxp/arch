# BOXP-1497 承認の効力と直接編集

現行仕様は vault の `Projects/task-board-conditions/spec.md`（規則 5〜8・10）。票の Conditions にある【承認】1 件を、本人経路の登録・手の編集・取消・記録（`conditions_seal`）がどう変えるかを扱う。

- `lean Conditions.lean`（lock-model の `lean-toolchain` と同じ版）の出力が `enumeration.txt`。証明するのは、登録以外の操作では効力が生まれないこと（任意の順序・長さ）、撤回がその場で効くこと、撤回が記録された後は登録し直さない限り戻らないこと、記録が行も効力も変えないこと。
- `task-board-todos-test.bb` の `conditions-follow-the-model` が、7 操作の長さ 4 までの全ての並び（2800 通り）を helper の実関数に流し、効力と記録の状態を比べる。
- 扱わないもの: 複数の項目、同じ ID の重なり、登録のやり直し（新しい ID になる）、Notes の文面、発信元の偽り、実際の同時実行。書き込みの競合は同じテストの rule 11 と、既存の比較付き入替えのテストが見る。
- 仕様そのものが正しいかは証明しない。必須 CI の `lock-model / lean` には載せていない（列挙の再生は必須 CI の runner test で動く）。
