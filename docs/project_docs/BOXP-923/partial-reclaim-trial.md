# BOXP-923: 部分回収の試算（K1 追跡ファイルだけ、削除なし）

現行仕様: Obsidian `Projects/codex-workspace-cleanup/spec`（2 節）。設計と実測: `Projects/codex-workspace-disk-growth/cleanup-design-BOXP-923`。
本人の承認（CD-03）は、候補判定の 2 点の是正・隔離復元試験・削除しない試算の配備と観測まで。
停滞レビュー BOXP-954（`Projects/codex-workspace-disk-growth/stagnation-review-BOXP-954`）の案2で、数える範囲と時間上限の作りを狭めた。

## 変更

- `partial-reclaim-trial!`: run の中で、GitHub にある commit と bytes まで同じと証明できた追跡ファイル（K1）を数え、
  `$ROOT/metrics/partial-reclaim/<開始時刻>.edn` に残す。**消すコードも、有効にする設定値も無い。**
- 設定は `generated-reclaim.edn` の `:partial`（`:off` 既定 / `:dry-run`）。`:mode :on` は受け継がず、`:partial :on` は `:off` 扱い。
- K1 の主張は1文: 「ファイル F は、GitHub のリポジトリ R の commit H の path P の blob と bytes が同じで、権限が checkout で戻る形
  （100644 は rw-r--r--、100755 は rwxr-xr-x）と完全に一致し、H の `.gitattributes` が P に変換属性を付けない」。
  - R と H はクローンの `.git` のファイル（HEAD・ref・packed-refs・config の remote.origin.url）を読むだけ。**クローンの中で git を走らせない。**
  - H の tree（path・mode・blob id）と `.gitattributes` の中身は GitHub の API から読む。手元の object・index・ref・replace・設定・属性ファイルは証明に使わない。
    tree が truncated・取れないときは数えない。属性は、GitHub から取った `.gitattributes` だけを置いた一時ディレクトリと空の bare リポジトリで、
    system/global 設定なしの `git check-attr` に聞く。
  - bytes は blob の SHA-1（`blob <size>\0<bytes>`）を runner が直接計算して比べる。
- **K2（クローン丸ごと）は数えない。** 「新しい clone で同じ物が戻る」は手元の状態の列挙に終わりがなく、gate で 7 件の穴が出た。
  TD-03 の事前試算の 3.0GB を K2 の上限として扱う。
- **時間上限は外から1か所。** runner は試算を `setsid` した子プロセス（`partial-reclaim-trial --child <report>`）として起動し、
  上限（既定 3600 秒）＋猶予（既定 60 秒、`CODEX_TASK_BOARD_PARTIAL_RECLAIM_GRACE_SECONDS`）を過ぎたら、または runner の drain が始まったら、
  プロセスグループごと `kill -KILL` して `:budget` / `:stopped` と書く。子の中には時間の約束は無い（`timeout` コマンドには頼らない。
  この環境の uutils `timeout` は孫を残すことを BOXP-954 で確認）。
- runner が止まって子だけが残った場合（子は別のプロセスグループなので runner より長く生きうる）: 次に始めるとき、記録が `:running` で、その pgid の先頭が
  まだ `partial-reclaim-trial` の子なら、上限＋猶予を過ぎていればグループごと止めて `:stopped`（`left-running`）、過ぎていなければ新しい回を始めない。
- runner の loop から 1 日 1 回、定期回収とは別の future で起動する。手動は `task_board_runner.bb partial-reclaim-trial`（同じく外から止める）。
- 残した保護: 是正 2 点のうち vault と人の一覧（`$ROOT/partial-reclaim-keep.txt`）の run-id の前方一致、run 単位の保護（動作中・最新 2 run・12 時間以内・完了後 3 日・
  開いたファイル・作業場所）、hardlink・symlink の先・`.git` の中。到達不能 object の是正は K2 とともに不要になった（K1 は object を使わない）。

## 確かめ方

- `tests/codex-workspace/task-board-partial-reclaim-test.bb`（9 test / 78 assertion）: 期待値は仕様 2 節の例から。
  - 手元の変更・chmod・0600・assume-unchanged・手元の `.gitattributes`・replace ref・fsmonitor/sshCommand/filter の設定・worktree・GitHub に無い HEAD・truncated な tree。
    クローンに仕込んだプログラムは1つも起動しないこと、書き込みが報告以外に無いこと（前後の全ファイル比較）。
  - 外から止める: TERM を無視する偽 `find` が孫を作り走り続けても、上限 1 秒＋猶予 1 秒で `:budget`、drain で `:stopped`、どちらもプロセスが1つも残らない。
  - 隔離復元: 候補を実際に消し、GitHub 側（bare）から H を新しく clone した物だけで戻して bytes と権限が一致。
- 実データの標本（checkout 40 個、読み取りのみ）で旧版と新版の K1 を比べ、件数・容量とも同じ（30,849 件・1.46GB）。違いは `.git` が壊れた 8 個の保護理由の名前だけ（どちらも 0 件）。
- 旧版 32d73a998 では同じテストが失敗（20 failures, 2 errors。偽 GitHub の応答の形を変えたので、K1 の数の差には形の違いも混ざる）。

Lean・TLA+ は使わない。K1 は入力 → 判定の述語で順序の規則が無く、並行は「子をプロセスグループごと止める」1点だけで直接テストで見る。
実際の並行実行は網羅していない。将来削除を足すときは、票の claim・heartbeat との競合があるので TLA+ の要否を先に判断する。

扱わないこと: GitHub 上で H がどの ref からも届かなくなり後で消える場合（main の既存の回収と同じ前提）。子がさらに `setsid` して
自分のプロセスグループを出たプロセスは止められない（git・find・grep はしない）。

戻し方: `:partial` を消す（`:off`）。コードは revert。
