# BOXP-826: Task Board runner に本人指定の別モデル引き継ぎを実装する

## 目的

BOXP-822 では、実行中の claude-fable が rev 非対応の dotfiles helper で自分の票の担当を claude-opus に変え、
run 終了時の Ready 継続が開始時の担当（claude-fable）を書き戻して再起動した。BOXP-824 で仕様案を作り、
Owner は選択 1（本人が引き継ぎ先を明示した場合に限り、担当からの引き継ぎ要求を認める。独断でのモデル変更は不可）を選んだ。
この票はその実装・PR・検証まで。マージ・配備は別判断。BOXP-822 は変更しない。

仕様（正本）: Obsidian vault `Projects/task-board-assignment-integrity/spec.md` の「run 終了時の担当引き継ぎ（BOXP-826）」節。

## 方針

1. Owner の明示 = 票の Conditions の【承認】で本文に `引き継ぎ先: <担当名>` を含むもの（seal・由来・Owner 返信の検査付き）。TODO は根拠にしない。
2. run 終了時、票ロック内で読み直した担当で判定する（表は仕様に記載）。
   - 外部 rev 変化 → 従来どおり superseded。ただしカードの `assignee::`（その rev と一緒に書かれた担当）と票の担当が違えば Blocked。
   - rev 無しの担当変更 → 【承認】があれば引き継ぎ（lane そのまま・新 rev）、無ければ Blocked / boxp（旧担当にも新担当にも渡さない）。
   - `TASK_BOARD_HANDOFF: <担当>` → 【承認】があり gate 通過済みの continue なら Ready・新担当・新 rev、そうでなければ Blocked。
   - 無効な担当 → Blocked / boxp。
3. 計画停止などで完了処理を通らなかった run は、次の lock 取得時に同じ判定をする（`assignment-runs/<票>.edn`）。
4. BOXP-814 の票→カード投影は、run の lock がある票では行わない。
5. runner は担当の process に `CODEX_TASK_BOARD_TICKET` を渡し、hermes / dotfiles の helper は run 中の自票の担当変更を拒否する（exit 4）。
6. 継続予算・PR gate 再試行数・Notes・Conditions・TODO は消さない。

## 検証

- TLA+（`tests/codex-workspace/tla-handoff-model/`）: 順序の全組み合わせで 4 性質。最初の仕様案に反例が出て仕様を直した（README）。
- 表のテスト（`tests/codex-workspace/task-board-handoff-test.bb`）: 判定関数を全行列挙、Conditions の根拠判定。
- runner-test の 5 case: BOXP-822 型、HANDOFF あり/なし、承認付きの直接変更、Owner 更新後の書き換え、中断後の再開。origin/main では全て失敗、変更後に通過。
- Lean は使わない（有限入力の純関数で表のテストが全列挙。順序の性質は TLA+）。

## 扱わないもの

- 担当 process が票とカードの rev まで偽造する書き換え（Owner の helper 更新と区別できない）。
- Obsidian Sync の後勝ち同期など実際の並行性。
- run 外で票に書かれた無効な担当の Blocked 化（BOXP-824 案 R4 の run 外部分）。現行どおり着手候補にしないだけ。

## codex review 指摘への対応（P1 2件）

- localllm の文書更新を適用した run でも担当の判定をする。超過と引き継ぎはせず、開始時と違う担当なら Blocked・boxp（`docs-applied-transition`）。回帰: `localllm-docs-test.sh` の `test_assignee_changed_during_a_docs_run_blocks`。
- 再開時確認の記録は遷移を書き終えてから消す。失敗したらその tick は着手しない。回帰: `task-board-handoff-test.bb` の `resume-record-survives-a-failed-transition`。
- どちらのテストも修正前の runner では失敗し、修正後は通る。

## codex review 指摘への対応（2回目、P1 2件）

- 票→カードの投影は、書き込みの直前にも ticket guard の中で run lock を確かめる（`project-ticket-assignee!`）。観測の後に run が始まったらカードの担当を書き換えない。回帰: `task-board-assignee-projection-test.bb` の `run-started-after-the-observation-is-not-projected`。
- 例外の経路でも、外部 rev 変化があるときは超過で終える前に担当を判定し、rev と共に書かれた担当と違えば Blocked・boxp にする。回帰: runner-test `test_handoff_change_after_owner_update_blocks` に BOXP-868（Owner 更新 → 担当の書き換え → runner 例外）を追加。
- どちらのテストも修正前の runner では失敗し、修正後は通る（証跡 `/home/boxp/verification-artifacts/BOXP-826/review-fix2-20261129/`）。
