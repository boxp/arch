# BOXP-813: tfaction のチェックサム生成で Renovate の自動更新が止まる問題の恒久修正

## 原因（現物で確認）

- Renovate PR（例: arch#15848）は `renovate[bot]` の commit の上に、tfaction（GitHub App `boxp-tfaction`）が
  `aqua-checksums.json` 更新 commit（author `162872338+boxp-tfaction[bot]@users.noreply.github.com`）を積む。
- Renovate は自分以外の作者の commit を見ると PR を「Edited/Blocked」とし、以後 rebase も版の更新もしない。
- 同じ頃に `enable-auto-merge` が一時的なエラー（`Pull request is in unstable status` / `Base branch was modified`）で
  失敗すると、再試行の経路（Renovate の rebase → CI の再実行）が止まっているので PR が取り残される
  （#15848 は main より 65 commit 遅れていた）。

## 変更

1. `renovate.json5` に `gitIgnoredAuthors: ['162872338+boxp-tfaction[bot]@users.noreply.github.com']` を追加。
   - tfaction の生成 commit だけを無視する。人の commit は従来どおり Edited/Blocked として上書きしない。
   - rebase で生成 commit は捨てられ、新しい head で tfaction がチェックサムを作り直して検証する。
2. `wc-enable-auto-merge.yaml` の「Keep auto-merge disabled」step を、判定が enable でないとき失敗させる。
   - 1 の副作用で Renovate 自身の automerge（branch status が green なら merge）が BranchModified で止まらなくなる。
     plan 差分などで automerge しない PR（BOXP-651 の判定、BOXP-670 の hold 等）を Renovate が merge しないよう、
     check を red にする。required check は `status-check` で、この job に依存しないため人による merge は従来どおり可能。

3. `renovate.json5` に `platformAutomerge: false` / `reattemptPlatformAutomerge: false` を追加（codex review P1 対応）。
   - GitHub の auto-merge は required check（`status-check`）しか見ないので、Renovate が rebase 後などに
     auto-merge を有効にすると、2 の失敗（必須でない check）を無視して plan 差分のある PR が merge され得る。
   - GitHub の auto-merge を有効にするのは `wc-enable-auto-merge.yaml` の判定が enable の時だけにする。
     Renovate 自身の automerge は全 check が green の時だけなので 2 の失敗で止まる。
   - `test.yaml` の `disable-auto-merge`（BOXP-651）は多重防御として残す。

## 維持するもの

- チェックサム検証・署名検証・main 保護・既存 hold（BOXP-670）・人の手動変更。権限は増やさない。
- BOXP-459 の日次棚卸しとは競合しない（PR の close/merge 操作はしない。Renovate の通常の rebase と CI で追従させる）。

## 確認

- `renovate-config-validator` の CI が通ること。
- merge 後、次に tfaction が checksum commit を積んだ Renovate PR で、base 更新後に Renovate が rebase し
  （Edited/Blocked が付かない）、checksum 更新・plan・enable-auto-merge が再実行されることを確認する。

## 仕様先行・Lean/TLA+ の判断

設定と CI の分岐 1 つの変更で、状態機械として述べる規則は Renovate と GitHub の外部の応答で決まる。Lean・TLA+ は使わず、
merge 後に実 PR の挙動で確認する。
