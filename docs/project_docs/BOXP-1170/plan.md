# BOXP-1170: lolice の計画再起動を check 専用で定時判定する

- 正本: Obsidian `Projects/BOXP-1165/os-kernel-update-policy.md` §13–14（承認なしの計画再起動、承認と権限の境界）
- 現行仕様: Obsidian `Projects/BOXP-1165/planned-reboot-spec.md`（feature `planned-reboot`）
- 窓（本人了承 2026-12-09）: JST 土曜 13:00 worker 1 台、日曜 13:00 CP 1 台、前日 13:00 に返事不要の予告

## 今回やること

1. 仕様ノートに規則（全体条件 G1–G7、台ごとの条件 N1–N11、結果と通知）と例 E1–E35 を書く。
2. 例から試験 `ansible/tests/test_planned_reboot.py` を書き、先に失敗させる。
3. 読み取りだけの role `planned_reboot`、standalone playbook `planned-reboot.yml`、設定 `ansible/vars/planned_reboot.yml`（hold と前提未了）、
   定時 workflow `.github/workflows/planned-reboot.yml`（金・土・日 04:00 UTC）を足す。
4. merge 後に手動起動で実行証跡を確かめ、2 週間（予告 4 回・窓 4 回）の check を観測する。

## やらないこと

本番の自動再起動の有効化、再起動、cordon/drain、OS・package の更新、印の書き込み、Plan lock の取得、権限の追加。
実行の入口（mode 入力・強制入力）を作らない。

## 判断

- 変更系の排他 group には入らない（GitHub の concurrency は待ちを 1 つしか持たず、新しい待ちが Apply の待ちを取り消すため）。
  代わりに Apply Ansible / Upgrade Kubernetes / Worker HWE Kernel の未完了 run を読んで延期する（既存 Plan CP と同じ `actions: read`）。
- Lean: 使わない（1 回の入力→出力の判定で状態を書かない。直接試験で足りる。停止・解除の状態機械は有効化票で）。
- TLA+: 使わない（check は何も変えない。手動・定時・他の変更系の重なりは実行の段で判断する）。
