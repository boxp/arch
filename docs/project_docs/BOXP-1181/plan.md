# BOXP-1181 Recurring Events を Hermes cron へ移し、コハコが担当を割り振る

仕様の正本は vault の `Projects/recurring-events/spec.md` 決まり 7〜13。

## なぜ単純に移せないか

Hermes は別 PVC に vault の同期コピーを持つ。`state.edn` は Obsidian の同期対象外で Hermes 側に無く、そのまま apply すると起票済みを知らずに二重起票する。

## 変更

1. arch: 評価器に `migrate-state` / `plan` / `assign` / `gate` / `gate-ack` と Event の `delegation` を足す。履歴は同期される `state.md` と旧 `state.edn` の和集合。`state.md` が無い間は従来の `dry-run` / `apply` の動きと記録先は変わらない。同じファイルを Hermes image に入れる。
2. lolice: cron の前処理、指示文、登録 script (`argoproj/hermes-agent/scripts/recurring-events/`)。merge だけでは job は作られない。

## 切替 (BOXP-1245 の配備確認後)

1. 両 image に新しい評価器があることを確かめる。`dry-run` に異常が無いことを確かめ、`state.edn`・`jobs.edn`・Events を退避する。
2. `migrate-state` を codex-workspace 側で実行し、Hermes 側の `state.md` と sha256 が一致するまで待つ。
3. 有効な Event に `delegation` を足す (起票の時刻・先行日数・有効状態は変えない)。
4. `codex_cron_jobs.bb disable recurring-events-apply`。実行中でないことも確かめる。
5. `register-job.sh --dry-run` → `register-job.sh`。次回予定を記録する。

## 戻し方

1. Hermes の 2 job を pause し、実行中でないことを確かめる。
2. codex-workspace 側と Hermes 側の `state.md` の sha256 が一致するまで待つ (同期前に旧 job が動くと、Hermes が起票した分を知らずに再起票しうる)。
3. `codex_cron_jobs.bb enable recurring-events-apply`。
4. `state.md` は消さない。旧 `apply` も `state.md` を読み、そこへ記録するので再起票しない。

## 検証

- `tests/codex-workspace/recurring-events-assign-test.bb`: 仕様の表から期待値を取り、実装前に失敗を確認した。
- 既存の `recurring-events-test.sh` / `recurring-events-lock-test.sh` は無変更で通る。
- Lean / TLA+ は使わない: 委任区分は順序に依存しない表、排他は既存の lock、起動元は常に 1 つにするため。Hermes と codex-workspace の間の同期の遅れによる競合は対象外 (BOXP-1370)。
