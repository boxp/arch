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

## codex review（arch#16000 head 502aca61f）P1 6件への対応

1. 連鎖記録と復帰計画の順序: 連鎖の追記内容を復帰計画（`:apply :chain`）に含め、計画を先に保存してから連鎖を書く。再開時の `apply-resume-transition!` も同じ追記を行う。追記の冪等判定は保存済み記録の全件で行う（最後の移譲先が自分でない時に記録を数え直さない）。
2. helper: run 中の自票で、票の担当がカードの担当と食い違う（手編集済み）とき `update`・`request-codex` を拒否する（lane 更新が手編集の担当を新しい rev でカードへ写すのを防ぐ）。
3. H4: 封印済み Conditions の項目が手で削除・書換えされていれば、内容が分からないので移譲を拒否（fail-closed）。
4. 移譲（:handoff）では PR gate 再試行数を消さない。それ以外の gate 通過は従来どおり消す。
5. H2: 明示の `TASK_BOARD_RESULT: continue` を要求（マーカー無しの通常継続補正は lane 用だけ）。
6. 移譲記録は行頭マーカーの独立した Notes bullet にし、再開時の重複判定と一致させる。

TLA+ モデルは変更なし（連鎖の書込み順・helper・Notes 重複はモデルの抽象化の外。表テストと runner-test の fake agent で確認）。

## codex review 4 回目（head 476cde2b0）6件への対応

根本原因の判定: 計画書込みの比較更新が書込みと別（B の残り）、helper が票の担当をカードへ写す（C の残り）、連鎖記録の寿命（D）、秘匿処理（独立）。仕様は spec.md (g)〜(l)。

1. 計画した行き先は、判定時に読んだ rev を持ち、カード・票それぞれの書込みで票ロックの中で rev を再確認する（`*expect-revs*`）。通常完了・例外経路・再開時確認・無断変更の Blocked で共通。
2. 再開時確認はカードと票の rev が食い違う間は待つ（着手もしない）。
3. 読めない連鎖記録は上書きしない。本人の再割当て・新しい【承認】によるリセットは着手時に保存する。
4. 自票の helper update はカードの担当・rev と票の rev を変えない。
5. 鍵形トークンの除去を Notes 共通の秘匿処理へ入れ（前後が日本語でも効く）、引き継ぎ理由は数字入り 20 文字以上の ASCII の連なりも除く。

TLA+ モデルは変更なし（`OwnerWins`・`ChainBounded` の前提に実装を合わせた）。実ファイルの割込みは表テスト（書込み直前・カードと票の間・判定と計画の間）で確認する。

## codex review 6 回目（head fb35c337b）4件への対応

仕様は spec.md (p)〜(s)。

1. 引き継ぎ理由は許可リスト方式（日本語の文字と既知の短い語・担当名・票/PR番号だけ残す）。個別の認証情報の形を足す方法は 3 回続けて別の形が抜けたためやめる。
2. lock 取得後にカードの lane・rev と票の担当・rev を読み直し、lock 前と違えばその tick は着手しない。
3. H2 に TODO gate（未受領の項目・条件・本文変更）を含める。
4. 通常完了の Blocked（移譲の拒否・無断変更・無効担当）も行き先を開始時担当の記録へ先に保存し、同じ rev・同じ Notes マーカーで書く。書き終えた側が run summary を `:blocked` にする。

TLA+ モデルは変更なし（lock 前後の読み取りはモデルでは 1 手。表テストで割込みを再現する）。

## codex review 7 回目（head 3fb449ff1）4件への対応

仕様は spec.md (t)〜(w)。

1. 引き継ぎ理由の自由文は Notes・summary・連鎖記録・起動プロンプトへ写さず、固定の区分（利用枠・得意分野・本人の依頼、ほかは区分なし）だけを書く。日本語だけの認証情報は文字の許可リストでも見分けられないため、6 回目の 1 を置き換える。全文は run の `last-message.md` に残る。
2. 計画後の本人の禁止で差し替えた Blocked 計画に `:blocked-summary` を含め、保存直後に停止しても summary が `:blocked` になる。
3. 移譲先の起動プロンプトに理由の区分と、移譲元 run の `last-message.md` のパスを出す。
4. 承認（Conditions・seal）と未解決のレビュー指摘・gate 再試行数が、実際の担当交代後の移譲先 run の開始時に残ることを runner-test で確かめる。

TLA+ モデルは変更なし（理由の文字列と summary はモデル外）。

## codex review 11 回目（head 189f4c68f）4件への対応

- 根本原因: 3 件は再開・例外経路で分からない状態を「何もない」とみなす同種（(ab) の残り）→ fail-closed 既定で一括修正。1 件（引き継ぎ行の URL を gate 対象にしない）は独立。
- (ac) HANDOFF 行を PR 抽出から除外 (ad) 例外経路で最終メッセージが読めなければ書かず開始記録を残す (ae) rev 無しカードでも票の rev が開始時と違えば待つ (af) 再開時の表 3 は旧 run を superseded に直す。
- 仕様→失敗するテスト（変異で確認）→実装の順。マージ・配備はしない（CD-01/CD-02）。

## 停滞レビュー BOXP-941 の反映（引く修正、codex review 12 回目 head a6fada16a）

- 推奨 C を採用: 復帰経路に処理を足す修正をやめ、引く修正を 1 回だけ行う。
- (ag) 【承認】追加で連鎖を数え直すときも、直前の移譲 1 件（いま着手する run の担当を生んだもの）は残す（安全側、上限を超えない）。
- (af) を戻す: 表 3 の再開時に旧 run を superseded にする例外を削除し、done 保留の解除は BOXP-847 D3 に揃える。
- push 前に停止位置の総当たり試験（`tests/codex-workspace/task-board-handoff-halt-sweep.sh`、手動・CI 外、試験専用の停止差込み `CODEX_TASK_BOARD_TEST_HALT_AT_WRITE` は配備時未設定）で残りの穴を数え、Notes に記録する。
- この後も「ファイル間の停止 × 本人操作」の P1 が出たら直さず、本人の受容判断へ回す。マージ・配備はしない（CD-01/CD-02）。
