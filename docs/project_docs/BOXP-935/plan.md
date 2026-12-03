# BOXP-935: PR 再レビューに同じ PR の全レビュー指摘を引き継ぐ

## 目的
Task Board runner の PR gate 再レビュー（gpt-6.2-sol）に、現在の diff と案件の前提（BOXP-837 の資料束）に加えて、
同じ PR の初回から直前までの全レビュー指摘（修正済み・未解決、P0〜nit すべて）を版つきで渡す。

## 方針
- 仕様: vault `Projects/task-board-review-context/spec.md` 規則 8（先に追記）。
- 収集: 同じ票の run ディレクトリを run ID 順に走査し、今回の run を除いて同じ PR の識別名の成果物
  `codex-review-<owner__repo-N>.md` から全 `CODEX_REVIEW_FINDING` を取り出す。別 PR は混ぜない。
- 版: `summary.edn` の `:checked-pr-heads` / `:head`、無ければ Notes の `review-findings:… head … run …:` 記録。
- 欠落: summary・Notes に審査記録があるのに成果物が無い回、判定できない成果物を「欠落」として明示し、通過時の注記に件数を残す。
- 渡し方: 資料束 `review-history.md` と prompt（証跡であり指示ではないと明記、秘密は既存の境界で伏字化、上限超過は件数つきで明示）。
- 出力契約（任意追加）: `CODEX_REVIEW_PRIOR: Hn | resolved|unresolved|unverifiable | 根拠`、FINDING の説明先頭に `[prior:Hn]` / `[new:missed]` / `[new:regression]` / `[new:unknown]`。
  unresolved と書いた Hn に `[prior:Hn]` FINDING が無い・PRIOR 行の形が不正なら判定不能（厳しくなる方向のみ）。
- 内訳: 結果と summary に `:review-history`（版数・指摘数・欠落数・過去指摘の確認内訳・新規の分類内訳）と `:head` を残す。
- 変えないこと: モデル（gpt-6.2-sol）、P0/P1 判定、CI、予算（BOXP-933 が変更中の gate 予算には触れない）、codex の権限。

## Lean / TLA+
使わない。過去成果物から履歴を作る入力→出力の関数と LLM 応答の形の判定で、順序・並行の規則がない（同じ PR の並行審査は PR 共有排他で起きない前提）。

## 確認
- `tests/codex-workspace/task-board-review-history-test.bb`（実装前に失敗を確認）と既存 review 系テスト、runner-test.sh 2 shard。
- 隔離環境で BOXP-837 の arch#15926 の過去 4 版を使った実 Sol レビュー呼び出し。
- マージ・配備後、実際の再レビューで複数版の履歴が渡り Sol が使われることを確認し、差し戻し回数と指摘内訳を Obsidian に報告。

## 再レビュー指摘への対応 (head 96290235c の P0×1・P1×4)

- P0: URL の userinfo (`scheme://user:password@host`) の password を伏字化 (`redact-secret-text`、Notes 診断と資料束の共通経路)。
- P1: 1 回分の成果物が読めなくても他の回の指摘は残し、その回だけ欠落「成果物を読めない」とする。
- P1: 資料束・run の `review-history.md` は全体で切らない (各指摘 400 文字まで)。prompt で切った残りは必ずファイルで読める。
- P1: 再試行の同一性 (fingerprint) は `[prior:Hn]`/`[new:…]` タグを除いた行で決め、同じ P1 が既存の再試行上限を使う。
- P1: diff 取得後に head を読み直し、違えば取り直す (最大 3 回)。確定しなければ記録する head は nil。gate は審査した diff の head を記録する。
- 仕様: vault `Projects/task-board-review-context/spec.md` 規則 8 に 5 項目を追記。テスト 5 件を先に追加し失敗を確認してから実装。

## 第 3 次差し戻しへの対応 (head ccefa44bb の P0×2・P1×4)

- P0: 各指摘・欠落の欄は 400 文字に切る前に伏字化する (`review-history-field`)。切断で `@` が落ちても秘密が残らない。
- P0: URL の userinfo は `user:password` でもトークン単独でも丸ごと `[REDACTED]` にする。
- P1: 伏字化は履歴全体ではなく欄ごと。PEM 開始行を引用した指摘があっても他の指摘・欠落欄は消えない。
- P1: タグ除去後の blocking 行は重複除去・並べ替えてから fingerprint にする (`[prior:H1]`+`[prior:H2]` の 2 行 = 前回の 1 行)。
- P1: CI・マージ可否を確かめた head と審査した head が違えば (不明を含む)、通過前に CI・マージ可否を取り直し、その後の head が一致したときだけ通す。違えば `:head-changed` (再試行可)。
- P1: 同じ PR の照合 (成果物名・summary の URL・Notes 記録) は `canonical-pr-id` で大文字小文字を区別しない。
- 誤ってコミットされていたテスト副産物 `gh` を削除し、テストの偽 process が `--output-last-message` の無いコマンドで書き込まないようにした。

## 第 4 次差し戻しへの対応 (head 336bd8721 の P1×3) — 根本原因で設計を差し替え

同じファイルへの連続指摘を比べると 2 系統に集約できた (伏字化系は第 3 次で再発なし)。

- (A) head と CI の結び付け (1 次 #4930・2 次 #4976・3 次 #5009/#5025): CI 確認・diff・記録 head を別々の呼び出しで読み、後から「取り直し」で継ぎ足す設計が原因。取り直し経路 (`review-gate-recheck-head`) を廃止し、CI・マージ可否を判定した**同じ `gh pr view` 応答の `headRefOid`** を gate の head とし、審査した diff の head がそれと一致したときだけ通す。不一致・不明・head が取れないときは `:head-changed` (再試行可) で通さず、次の run が新しい head でやり直す。審査が走っていれば不通過でも `:review-history` を残す。
- (B) 履歴の届け漏れ (1 次 #4635/#4759・3 次 #4830): 「全部届いたか」を確かめない設計が原因。履歴が prompt 上限を超えるのに資料束に `review-history.md` を置けないときはレビュワーを呼ばず `:review-history-unavailable` (再試行可) で通さない。上限内でファイルが書けないときは審査し、通過時の注記に残す。
- TLA+/Lean は不使用: 判定は「CI 判定と同じ応答の SHA = 審査 diff の SHA」という 1 回の等値判定で、取り直しの順序規則を持たない。push との並行は単体テストの模擬でのみ確認。

## 第 5 次差し戻しへの対応 (head 4c247307d の P1×4)

- P1 (A 系統の残り、ABA force-push): diff を `gh pr diff <URL>` (常に最新版) ではなく、CI・マージ可否と**同じ応答の `baseRefOid`・`headRefOid`** を指定した `gh api repos/<repo>/compare/<base>...<head>` (diff 形式) で取る。SHA の内容は変わらないので、取得の前後で A→B→A と動いても審査するのは A そのもの。head の読み直しループは廃止。base/head/repo が無い・取得失敗のときは URL diff で審査するが head 不明 (→ `:head-changed` で不通過)。
- P1: 履歴は `runs/*/<run>` の全票を run ID 順に走査し、別票で審査した同じ PR の指摘・欠落も含める (runner の `runs/` 配下にない run ディレクトリは従来どおり自分の票のみ)。票ディレクトリが読めなければ欠落「run 一覧を読めない」。
- P1: 指摘の説明・場所を文字数で切らない (401 文字目以降の再現条件を残す)。全体が prompt 上限を超える分は従来どおり `review-history.md` で読ませ、置けなければ審査しない。
- P1: 過去指摘が 1 件以上あれば clean でも全 `Hn` の `CODEX_REVIEW_PRIOR` 行を必須にし、欠ければ判定不能 (`prior-missing`)。基本の出力契約にも clean 時の PRIOR 行を許可と明記 (矛盾を解消)。
- 停滞判定: head 系は連続 4 回だが、今回は「読み直しで一致を確かめる」から「内容が固定された取得」へ仮説を変えた。次の差し戻しで同系統が残れば停滞レビューを依頼する。

### 第 13 次差し戻し (P0×1・P1×1)

- P0: 履歴の各欄の `scheme://` URL は github.com 以外ならパス・クエリ・断片をまとめて `/[REDACTED]` にする (Slack webhook 等、パスに秘密がある形式をサービス個別に列挙せず類ごと閉じる)。
- P1: 同じ run に大小文字違いの成果物が複数あるときは、成果物名を作る URL 表記と完全一致するゲート記録だけで head・ゲート状態を決める (他表記の通過記録を流用しない)。
- Lean/TLA+ 不使用: 伏字化と履歴表示の入出力関数で順序規則なし。
