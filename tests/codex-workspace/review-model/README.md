# コメント状態モデル

仕様の「外部変化では状態不変」は `external_unchanged`、編集で状態不変は `edit_unchanged`、終状態からの変更は開き直しだけは `terminal_only_reopens`。`lean --run Review.lean` は全3状態×5操作を列挙する。rev・本文・永続化・同時実行は抽象化し、実装照合と実プロセス試験で扱う。

`lean --run tests/codex-workspace/review-model/Review.lean` の出力は `enumeration.txt` と一致する。`bb tests/codex-workspace/task-board-home-apply-review-test.bb` は全15組の状態を照合する。未許可の操作は実装では競合として拒否し、状態が変わらない点をモデルと照合する。並列追加試験は同一プロセス内のスレッドであり、別プロセス間や外部同期との競合は保証しない。

列挙の深さは各初期状態から1操作。外部変化は操作を送らない場合で、実装の更新関数は呼ばない。残りの12組は実装で処理する。照合対象は操作後の状態で、競合応答や版の検証は別の試験で確認する。
