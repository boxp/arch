# BOXP-1152: 独立Claudeレビューの未確認事項と過去記録の欠落を区別する

## 背景

BOXP-1150 の調査で、本人指定の独立 Claude レビュー（規則 6.1、BOXP-1143）が、
次の 3 種類の注記をすべて「合格の確かさを下げるもの」として扱い、どれか 1 つでもあれば
`claude_review_unverified` で止めていることが分かった。事例は BOXP-1136 / PR #16411
（run 20261208T124247Z）。

- 未確認 1 件: 配備前提（BOXP-1131 が Done になってから本番反映）を Claude が確かめられない
- 過去所見の確認不能 3 件: 同じ内容
- 過去レビュー証跡の欠落 2 件: R4・R5（codex が所見なしで止まった回）

欠落 2 件は過去の記録なので消えない。このため現行仕様では、この PR に何度指定しても必ず止まる。
本人は案A（判定規則を見直す。必須レビューは維持）を選んだ。

## 方針（仕様: vault `Projects/task-board-review-reviewer-designation/spec.md`）

1. **規則 6.1 の改訂**: 注記を 2 つに分ける。
   - (a) 現行版の確認不足 → 従来どおり止める: `CODEX_REVIEW_UNVERIFIED`、過去所見の unverifiable/unconfirmed、
     履歴ファイルを書けなかった、履歴の読み取り失敗（summary・成果物・run 一覧・Notes を読めない、収集失敗、種類不明）。
   - (b) 過去レビュー記録の欠落（成果物が無い・判定できない回・ゲート記録が無い・版が確定できないなど）→
     止めない。合格の注記と `:reviewer :history-gaps` に監査記録として残す。
   - 欠落は履歴を作るときに `:kind :absent | :unreadable` を付ける。種類が無い・混在は `:unreadable`（止まる側）。
2. **規則 5.2 の新設（配備前提の確認）**: Conditions の `配備前提: <票ID>[、<票ID>…] が Done` 形の項目を runner が読み、
   票の front matter の status が `done` か確かめる。
   - すべて Done → 事実（CD 番号と票 ID）だけを Claude の依頼文に載せる。前提の本文・由来は渡さない。
   - Done でない・票が無い・読めない、または `配備前提` を含むのに形が読めない → Claude も Codex も走らせず
     `deploy_prerequisite_unverified`（owner、再試行なし）で止める。
   - 指定の無い Codex の gate は変えない。
3. 診断文から、runner に経路の無い「未確認を受け入れて同じ head で再指定」を外し、次の手を案内する。

## 範囲外

- BOXP-1136 / PR #16411 への個別例外、再レビュー、元票の再投入、拒否済み作業の移送（本票は事例としてテストに使うだけ）。
- 未解決の P0/P1 や今回の確認不足を合格扱いにすること。

## Lean / TLA+

使わない。規則 5.2・6.1 の改訂は、Conditions の行と前提票の status から「止める／渡す」を決める関数と、
欠落の種類で注記を分ける関数で、状態も順序も持たない。仕様の例 29〜34 の直接テストで確かめる。
前提票の status が確認後に戻る時間差は扱わない（仕様の既知の限界）。

## 確認

- `tests/codex-workspace/task-board-review-reviewer-designation-test.bb`（例 29〜34 を追加。実装前に失敗を確認）
- 既存のレビュー系テスト、runner テスト、CI、必須レビュー
- マージ後に /opt runner がマージコミットと一致することを確認（配備確認）

## レビュー対応（2026-12-08, codex review P0）

- `配備前提: A が Done、かつ B が Done` で A だけを確かめて合格しえた。`Done` の後ろの説明に票 ID の形（大文字小文字を問わない）・`Done`・`前提` が出る項目は「読めない前提」として止める（fail-closed）。仕様の例 34 とテストに追加。
