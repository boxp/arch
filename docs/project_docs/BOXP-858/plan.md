# BOXP-858: 5分以上かかる GitHub Actions の週次棚卸し

一度きりの棚卸し（BOXP-671）の測り方を引き継ぎ、毎週同じ物差しで測って Obsidian へ記録する。GitHub は読むだけで、CI の再実行・workflow や必須チェックの変更・自動修正はしない。

## この PR の変更

- `docker/codex-workspace/ci-inventory/ci_inventory.bb`: 収集・集計・報告・通知の本体。agent も LLM も使わない。
- `docker/codex-workspace/recurring-events/vault-seed/Infrastructure/Codex Cron/jobs.edn`: seed に command job `ci-weekly-inventory` を 1 件追加（entrypoint が id の無いときだけ live の jobs.edn へ足す既存の仕組み）。09:25・15:25・21:25 JST に起動し、直近の終わった週が報告済みなら何もしない。
- `docker/codex-workspace/Dockerfile`: image へ入れる。
- `tests/codex-workspace/ci-inventory-test.bb` ほか: 仕様の例の表から期待値を決めたテスト、seed の job の確認、CI への追加。

## 仕様・Lean・TLA+

- 仕様: vault `Projects/ci-weekly-inventory/spec.md`（配備まで `spec_status: proposal`）。
- Lean は使わない: 実行記録の表から区分を決める入出力の関数で、仕様の例をそのままテストにしている。
- TLA+ は使わない: 同時実行は `flock -n` で 1 本に絞り、再試行は次の起動だけなので、手順の入れ替わりを検査する対象が無い。

## 配備後の確認

1. live の `jobs.edn` に job があり、最初の起動が成功している。
2. `Projects/ci-weekly-inventory/latest.md` に実データの報告があり、取得漏れが明記されている。
3. 仕様を `current` に変え、現行仕様の索引へ載せる。
