# BOXP-1135: 作業コピーの保留理由を記録し、新規テスト用リポジトリを後片付けする

設計: Obsidian `Projects/codex-workspace-disk-growth/design-clone-and-merged-checkout-BOXP-1134`（C3・C4）。
仕様: Obsidian `Projects/codex-workspace-cleanup/spec` の §3（C3）・§4（C4）。

承認範囲（CD-01）: C3（分類の記録だけ）と C4（テスト自身が作る一時リポジトリの後片付け）だけ。
既存の作業コピーの削除・削除判定の緩和・C1/C2 は含まない。

## C3: `commit-not-on-github` で残した作業コピーに区分を付ける（記録だけ）

- `inspect-checkout` の残す判定は変えない。`commit-not-on-github` を返す時に、区分付けに使う `{:repo :shas}` を添えるだけ。
- 定期回収が run を残す理由に ` class=<区分>` を足す（`fixture` / `U1` / `U2` / `U3` / `unknown`）。理由の先頭の語・退避（salvage）の対象判定は不変。
- 区分:
  - `fixture`: run の `tmp/` の下・場所に `workspaces` の段がある・origin のリポジトリが GitHub に無い（404）。
  - それ以外は GitHub に無い commit ごとに U1（tree が比べる相手と同じ）/ U2（足した・変えたファイルが比べる相手の同じ場所に同じ blob）/ U3（それ以外）/ unknown（比べられない）を当て、重い方（U1 < U2 < unknown < U3）を採る。
  - 比べる相手: GitHub にあると確かめた、作業コピーの HEAD と `refs/remotes/origin/<既定ブランチ>` の先。
- GitHub への問い合わせは 1 回の回収で `CODEX_TASK_BOARD_HOLD_CLASS_MAX_LOOKUPS`（既定 300）まで、区分のための git は 1 作業コピーにつき合計 60 秒まで。越えたら `unknown`。失敗も `unknown`。
- 記録: `prune: hold` の行、`metrics/workspace-capacity.edn` の `:hold-class`・`:held-by-class`・`:held-bytes-by-class`、`workspace-metrics` の `held-bytes-by-class=`。

## C4: `task-board-runner-test.sh` の一時ディレクトリを後片付けする

- 始めに親の一時ディレクトリを作って `TMPDIR` をそこへ向け、終了時（成功・失敗・INT/TERM）に消す。
- `CODEX_TEST_KEEP_TMP=1` の時だけ残して場所を出す。
- runner が「試験用らしい」作業コピーを見分けて消すことはしない。既存の残骸も消さない。

## テスト

- 新ケース `test_prune_hold_class`: 仕様の表の例（fixture×2・U1・U2・U3・U2+U3→U3・上限 0 → unknown）と、すべての run が残ること。期待値は仕様から。実装前に失敗を確認。
- 既存の `commit-not-on-github` の行の期待値に区分を足す（どれもリポジトリに無い内容を足した commit で `U3`、または `tmp`・入れ子なら `fixture`）。
- C4 は手元で確認: 成功・失敗・TERM 中断で親が消え、`CODEX_TEST_KEEP_TMP=1` で残る。

## Lean / TLA+

- Lean: 使わない。C3 は入力 → 区分の述語、C4 は後片付けで、順序で変わる規則がない。
- TLA+: 使わない。記録の文字列を足すだけで、書き込み・削除・並行の規則を変えない。

## 切戻し

PR を revert する。理由の区分と記録の項目が消えるだけで、残す・消すの判定は変わらない。
