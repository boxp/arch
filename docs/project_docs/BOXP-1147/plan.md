# BOXP-1147: 独立Claudeレビューの適用条件をモデル系統からセッション分離へ変更

## 目的

BOXP-1143 の「本人指定の独立 Claude レビュー」は、規則 3.3 で担当が Claude 系（`claude*`/`fable*`）なら適用しない（`implementer-is-claude`）としていた。Task Board の担当はほとんど `claude-opus` なので、本人が指定しても実質効かない。本人承認（家経由）に基づき、独立性の根拠を「モデル系統」から「セッション・履歴の分離＋固定差分の読み取り専用静的評価」へ置き換える。

## 仕様（先に改訂）

Obsidian vault `Projects/task-board-review-reviewer-designation/spec.md`:

- 規則 3.3 を「セッション分離」に置換。runner が Claude 起動直前に、**実際に渡す起動引数と作業ディレクトリ** に対して機械的に確かめる。
  1. 新規・非永続（`--print`・`--no-session-persistence` 必須、resume/continue/session-id/fork-session なし）
  2. 読み取り専用: 起動引数を許可リストで判定（`--print`、`--output-format json`、`--model <名前>`、`--tools Read,Grep,Glob`、`--restricted`、`--strict-mcp-config`、`--no-session-persistence`、`--permission-mode default`、`--append-system-prompt <文>` だけ。各 1 回まで）
  3. 履歴非共有: 作業ディレクトリが run ディレクトリ直下の `claude-review-*` で、中身は `README.md`/`review-history.md` だけ。依頼文は許可リスト経路のみ（コード経路で決まり、テストで確認）
  4. 固定差分: head0 と指定 head の 40 桁一致（既存 3.2）
- 1 つでも不成立 → 既定 Codex、理由 `session-not-isolated`（停止ではない）。`implementer-is-claude` は廃止。`implementer-unknown` は保守的に維持。
- 監査: `{:agent "claude" :designation "CD-NN" :head <SHA> :implementer-lineage "claude"|"other" :isolation "session"}`、gate メッセージに `implementer <系統>, isolation session`。
- 例 7 改訂、例 20〜22 追加、既知のリスクに「同系統モデルの見落とし傾向」「環境変数は検査しない」を追記。

## 実装

`docker/codex-workspace/task-board/task_board_runner.bb`

- `review-reviewer-designation`: `claude-route?` 分岐を削除。
- `claude-review-args-isolated?` / `claude-review-session-isolated?`（純関数、許可リスト）を追加。
- `run-codex-review!`: `claude-review-command` を 1 回だけ作り、同じベクタを検査・起動。不成立なら claude-review-* を消して Codex＋`session-not-isolated`。
- 監査に `:implementer-lineage`・`:isolation`。

## テスト

`tests/codex-workspace/task-board-review-reviewer-designation-test.bb`

- 例 7 を新仕様へ更新、監査の期待値に新キーを追加。
- `session-isolation`: 許可リスト外の引数・必須欠落・値違い・作業ディレクトリ違いで false。
- `same-lineage-designation`: 同系統＋成立 → Claude 1・Codex 0、同系統/他系統＋不成立 → Codex 1・Claude 0＋`session-not-isolated`、同系統で指定なし＋Codex `cyber_policy` 拒否 → Claude 0（自動切替なし）、同系統でも依頼文は許可リストのみ。
- 実装前に失敗（スタブで 51 件 FAIL）→ 実装後 0 件。

## Lean / TLA+

使わない。適用判定は状態を持たない入出力の関数（論理積＋許可リスト）で、例 1〜22 の直接テストで足りる。新しい並行・再送の状態は増えない。

## 配備・確認

必須 CI と codex-review gate を通過後にマージ。image build・runner テスト成功、Pod 入替後に `/opt/codex-workspace/task-board/task_board_runner.bb` の sha256 がマージコミットと一致することを確認。別票の通常 gate が既定 Codex のままであること、実際の同系統 Claude レビューは本人指定時のみなので未発生なら「未観測」と記録。

## 範囲外

BOXP-1136/PR #16411、BOXP-1144/BOXP-1146（lolice #1798）など既存の停止票・PR への指定・再投入・再レビュー・マージはしない。runner・担当は指定を作らない。新規課金・鍵・権限追加なし。
