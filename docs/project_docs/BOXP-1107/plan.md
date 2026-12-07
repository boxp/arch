# BOXP-1107: Recurring events apply の競合回避を lock にする

## 問題

Codex Cron job `recurring-events-apply` の prompt が「`~/.codex-task-board/locks/` に他の実行中チケットがあれば apply しない」と agent に目視判定させていた。同ディレクトリには runner が flock 用に常設する空の `*.lock` と、ほぼ常にある実行中チケットの `BOXP-N.edn` があり、ほぼ毎日 apply が見送られた。`recurring_events.bb apply` 自体は Task Board を lock なしで書いていた。

## 方針 (現行仕様: vault `Projects/recurring-events/spec.md`)

1. `recurring_events.bb apply` は最初に `<vault>/.task-board-locks/recurring-events-apply.lock` を tryLock。取れなければ `skipped\tapply-already-running` で正常終了。
2. 候補ごとに runner / helper と同じ順序で board lock (vault writer lock → vault 内共有 lock → tmpdir ローカル lock) を待って取る。
3. lock の中で state / 票 / カードを読み直し、state にあれば `already-created`。採番は Tickets と Board カードの最大 + 1。票は同名が無いときだけ作り、その後に Board と state を書く。
4. 配備後、vault の prompt `Infrastructure/Codex Cron/prompts/recurring-events-apply.md` からロック目視判定 (手順 1) を外す (repo 管理外のため PR 外で更新)。

## 未起票 occurrence の扱い (Owner 承認 TD-01)

- 見送られた occurrence は手動起票しない。修正の配備後、通常の定期実行で candidate が起票されることを確認する。

## 検証

- `tests/codex-workspace/recurring-events-lock-test.sh`: 実プロセスで lock を持たせ、仕様の例 (無関係な lock で止まらない / board lock を待って runner の次番号で起票 / lock 待ち中に state に記録されたら作らない / apply 2 本目は skipped) を確認。実装前に失敗することを確認済み。
- Lean / TLA+ は使わない: 既存の runner / helper と同じ OS ファイル lock に乗るだけで新しい状態機械を足さないため。任意の割り込み順は網羅しない。
- 配備後: 最初の通常の定期実行で candidate が起票され、state / 票 / カードが一致することを確認する。
