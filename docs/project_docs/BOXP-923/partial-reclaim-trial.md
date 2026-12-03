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
- あわせて TD-02 の試算より厳しくした点: 全 ref を `ls-remote` か commit 照会で確認、`.git` 直下の見慣れないもの・独自 hook・
  partial clone を保護、`core.autocrlf=true` を K1 から除外、object を借りている別のクローンを依存とみなす。
- gate（codex review）の指摘で足した点（fail-closed に寄せる）:
  - `ls-remote` はクローンの中で走らせず、cwd `/` から `https://github.com/<repo>.git` に対して行う（クローンの設定を読まない）。
  - クローンの `.git/config` は `git clone` と branch 追跡が書く鍵（core の4つ・remote.origin.url/fetch・branch.*.remote/merge・user.name/email）だけを許し、
    それ以外（sshCommand・filter・include・fsmonitor・hooksPath など）があれば `git-config-unknown` で丸ごと保護。
  - assume-unchanged は `ls-files -v`（小文字）で見る（`-t` では出ない）。
  - 無視対象のファイルは node_modules なども含め一つでもあればクローンを K2 にしない（手で置いたファイルの再生成の根拠が無い）。
  - 権限が checkout で戻る形（100644 は rw-r--r--、100755 は rwxr-xr-x）と完全に一致しないファイルは K1 に入れず、そのクローンは K2 にしない。
  - 最後の run の途中で時間上限に達したら `:done` でなく `:budget` を記録する。
  - gate 2回目（P1 4件）: 証明を git の正規化後の clean でなく bytes に寄せた。K2 は HEAD の追跡ファイルが全部 K1 の基準で証明できるときだけ（変換属性・symlink・submodule があれば保護 `tracked-not-proven`）。K1 は作業ツリーと HEAD（`check-attr --source`）両方の変換属性を見る。`.git` の `info/`・`hooks/`・`description` は既定テンプレートと bytes 一致、`branches/` は空、`COMMIT_EDITMSG` は HEAD の message と一致、`ORIG_HEAD`・`FETCH_HEAD` の commit は GitHub にあること（`git-dir-not-template`）。fsck は `--no-reflogs`（reflog にだけある commit を保護）。ファイル走査の find にも残り時間を上限として渡し、時間切れは `:budget`。
  - gate 3回目（P1 3件）と共通原因の判断: 3回続いた指摘の多くは「`.git` や git の見え方を、危ない物を列挙して除く」形の漏れ。列挙をやめ、`.git` の中は許可リストにあるファイルだけ（それ以外は1つでも保護）、ref は `refs/{heads,tags,remotes}/` だけ、検査の git は `GIT_NO_REPLACE_OBJECTS=1` に統一した。時間上限は事前走査を含む1つの時計にし、上限に達していれば `:done` より `:budget` を先に判定する。残り時間が無くなった後は新しいコマンドを起動しない。run そのものを cwd にするプロセスも保護（ローカル review の P2 2件）。実データでは shallow clone（93件）なども新たに保護に回る（試算は小さく出る側）。

## 確かめ方

- `tests/codex-workspace/task-board-partial-reclaim-test.bb`: 保護の例、書き込みがないこと（前後の全ファイル比較）、
  隔離環境で候補を実際に消して GitHub の内容だけから戻し、bytes と mode が一致すること。
- 是正 2 点は、それぞれの判定を外すとテストが失敗することを確認した。

Lean・TLA+ は使わない（読み取りだけで、順序で変わる規則も新しい並行書き込みもない）。将来削除を足すときは、
票の claim・heartbeat との競合があるので TLA+ の要否を先に判断する。

戻し方: `:partial` を消す（`:off`）。コードは revert。
