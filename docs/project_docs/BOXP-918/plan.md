# BOXP-918: 担当判断による別モデルへの引き継ぎを Task Board runner に実装する

正本: Obsidian vault `Projects/task-board-assignment-integrity/spec.md` の「担当の判断による別モデルへの引き継ぎ（BOXP-917）」節。

## 方針

1. origin/main から branch を作り、arch#15920（BOXP-826、CONFLICTING）の再利用部分を移植する（main の Waiting lane と統合して衝突を解消）。
   - 再利用: 票の直接書換えの扱い（表 1・1'・1''・1u・2・3・4）、helper の自票担当変更の拒否、再開時確認、Blocked 書込み失敗時の行き先記録、run 中の投影停止。
   - 置き換え: 表 5・6（HANDOFF は【承認】引き継ぎ先が必須）→ H1〜H8 と本人指定の優先（`handoff-decision`）。
2. 仕様から表テスト（`task-board-handoff-test.bb`）を先に書き、失敗を確認してから実装する。
3. 連鎖の上限: runner root の `handoff-chains/<票>.edn`。本人の再割当て（開始時担当が最後の移譲先でない）・新しい【承認】引き継ぎ先・done で数え直す。表 3 の直接変更は数えずに続ける（TLC の反例から）。
4. 移譲の書込み: 行き先（担当・新 rev・Notes）を開始時担当の記録に先に保存してからカード→票に書く。途中で止まれば例外経路か次の lock の再開時確認が同じ行き先で書き直す（A に戻さない・連鎖を二重に数えない）。
5. TLA+（`tla-handoff-model`）: `HandoffOnlyApproved` → `HandoffOnlyFormal`、`ChainBounded`・`OwnerWins` を追加し、壊した版で各性質が破れることを確かめる。Lean は使わない（H1〜H8 は有限入力の純関数で表テストで全列挙できるため、仕様の判断どおり）。
6. runner-test の fake agent で例 1・2・3・8・10、書込み途中の失敗、旧担当が起動しないこと、継続予算が減りも戻りもしないことを再現する。

## しないこと

- arch#15920 のマージ、本番配備（今回の承認範囲外）。arch#15920 は本 PR を置き換えとして close する案を報告する（close は Owner 判断）。
- dotfiles#96 の変更（別リポジトリ。案内文の変更は後続 run で同じ票の範囲として扱う）。配備順序（BOXP-826 CD-02: worker が読む helper の拒否を先に配備）は変えない。
