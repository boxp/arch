# BOXP-923: 部分回収の試算（K1 追跡ファイル・K2 クローン、削除なし）

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（2 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923`。
本人の承認（CD-03）は、候補判定の 2 点の是正・隔離復元試験・削除しない試算の配備と観測まで。

## 変更

- `partial-reclaim-trial!`: run の中で「GitHub から同じものを取り直せる」と証明できた追跡ファイル（K1）とクローン（K2）を数え、
  `$ROOT/metrics/partial-reclaim/<開始時刻>.edn` に残す。**消すコードも、有効にする設定値も無い。**
- 設定は `generated-reclaim.edn` の `:partial`（`:off` 既定 / `:dry-run`）。`:mode :on` は受け継がず、`:partial :on` は `:off` 扱い。
- runner の loop から 1 日 1 回、定期回収とは別の future で動く（回収を待たせない）。1 時間で打ち切る。
  手動は `task_board_runner.bb partial-reclaim-trial`。
- 是正した 2 点: 到達不能 object のあるクローンを保護（`git fsck --connectivity-only --unreachable`）、
  vault と人の一覧（`$ROOT/partial-reclaim-keep.txt`）の run-id を途中までの書き方でも前方一致で保護。
- あわせて TD-02 の試算より厳しくした点: 全 ref を `ls-remote` か commit 照会で確認、`.git` 直下の見慣れないもの・独自 hook・fsmonitor や hooksPath の設定・
  partial clone を保護、実行ビットの食い違いと `core.autocrlf=true` を K1 から除外、object を借りている別のクローンを依存とみなす。

## 確かめ方

- `tests/codex-workspace/task-board-partial-reclaim-test.bb`: 保護の例、書き込みがないこと（前後の全ファイル比較）、
  隔離環境で候補を実際に消して GitHub の内容だけから戻し、bytes と mode が一致すること。
- 是正 2 点は、それぞれの判定を外すとテストが失敗することを確認した。

Lean・TLA+ は使わない（読み取りだけで、順序で変わる規則も新しい並行書き込みもない）。将来削除を足すときは、
票の claim・heartbeat との競合があるので TLA+ の要否を先に判断する。

戻し方: `:partial` を消す（`:off`）。コードは revert。
