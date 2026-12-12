# BOXP-1209: 現行仕様索引と状態の印の整備・定期検査（案A）

方針: Obsidian vault `Projects/obsidian-reference-policy/policy.md` 5 章の 1。承認範囲は票の CD-01（既存契約内の Claude Sonnet だけで、修正前後それぞれ 18 問 × 2 回を測る）。

## 手順

1. 修正前の基準測定（済み）: vault の .md の写しを作業場所に作り、`claude -p --model sonnet` で 18 問 × 2 回。読み取り専用の道具だけ。
2. 索引と印の是正（vault）: `spec_index.bb check` の 70 件を 1 件ずつ確かめて直す。未配備の案や履歴を機械的に現行扱いしない。
3. 定期検査（この PR）: `spec_index_watch.bb tick` を Codex cron の command job `spec-index-watch`（毎日 21:37 UTC、agent なし）で走らせ、前回に無かった食い違いだけを Backlog の票で知らせる。
4. 配備後に job の実行を確かめ、同じ条件で修正後の測定（18 問 × 2 回）を行って比べる。

## この PR の変更

- `docker/codex-workspace/task-board/spec_index_watch.bb`: 定期検査の本体。判定は `spec_index.bb` の `problems` をそのまま使う。vault は読むだけ。
- `docker/codex-workspace/recurring-events/vault-seed/Infrastructure/Codex Cron/jobs.edn`: seed に job を 1 件追加（entrypoint が id の無いときだけ live の jobs.edn へ足す既存の仕組み）。
- `tests/codex-workspace/spec-index-watch-test.bb`: 仕様 note の「例」の表から期待値を決めたテスト（実装前に失敗を確認済み）。
- `tests/codex-workspace/recurring-events-test.sh`、`.github/workflows/test-codex-task-board-runner.yml`: seed の job の確認と CI への追加。

## 仕様・Lean・TLA+

- 仕様: vault `Projects/spec-index-watch/spec.md`（配備まで `spec_status: proposal`、`spec_ticket: BOXP-1209`）。
- Lean は使わない: 前回の行の集合・今回の行の集合・票が開いているかから行動を決める入出力の関数で、例の表をそのままテストにしている。
- TLA+ は使わない: 同時実行は `flock -n` で 1 本に絞り、再試行は翌日の tick だけなので、手順の入れ替わりを検査する対象が無い。
