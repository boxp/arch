# BOXP-1381: CI 週次棚卸しの検出票を Ready で自動着手させる

BOXP-858 の週次棚卸しは、新規・悪化を見つけると Backlog・担当 boxp の票を作って止まっていた。原因調査・影響評価・対策の提案まで自動で進むようにする。

## この PR の変更

- `docker/codex-workspace/ci-inventory/ci_inventory.bb`
  - 通知票を Ready・担当 `claude-opus` で作り、調査の完了条件を受入条件に書く。
  - 開いている通知票が Ready・In Progress なら、新着を必須 TODO として足す（TODO が残る間は完了にならない）。
  - Waiting・Blocked・Backlog の票は触らず、新着は別の Ready 票にする。同じ workflow の再悪化だけは、Waiting・Blocked の元の票へ TODO を足す。
  - 状態を保存する前に落ちても、票にある「workflow・区分（PR か PR 以外か）・週」の行を見て二重にしない。
- `tests/codex-workspace/ci-inventory-test.bb`: 仕様の表から期待値を決めたテスト。一時 vault で本物の起票コマンド・TODO コマンド・runner の候補選びも通す。

変えないもの: 測り方・しきい値・知らせる条件・GitHub の読み取り専用・cron の時刻・CI の定義・他の定期票。

## 仕様・Lean・TLA+

- 仕様: vault `Projects/ci-weekly-inventory/spec.md` の 11。
- Lean は使わない: 票の一覧から行き先を決める入出力の関数で、仕様の表をそのままテストにしている。
- TLA+ は使わない: 棚卸し同士は `flock -n` で 1 本。runner との競合は「TODO を足す間に票が完了する」だけで、足した後の読み直しと再走をテストで確かめている。

## 配備後の確認

1. 稼働中の `/opt/codex-workspace/ci-inventory/ci_inventory.bb` が main と一致する。
2. 稼働版を一時 vault で動かし、起票が Ready・claude-opus になり、再走で重複しない。
3. 報告済みの週で `tick` を動かしても、本番の票が増えない。
