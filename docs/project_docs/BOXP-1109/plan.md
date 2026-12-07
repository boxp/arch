# BOXP-1109: Task Board runner の通常コードレビューを push 前に移す

## 目的

runner の通常コードレビュー（PR gate の codex review と同じもの）を、agent が GitHub へ送る前の未公開差分に対して行う。重大所見（P0/P1）が残るか判定不能なら送らず、ローカルで直して再レビューしてから push する。公開可否だけの専用審査は置かない。

## 方針

1. agent の環境に pre-push フック（`core.hooksPath` を `GIT_CONFIG_*` で差し込み）と gh シム（`PATH` 先頭）を入れる。
2. pre-push フックは push する各ブランチについて、送るコミットのメッセージ全部と merge base..head の差分を `run-codex-review!`（`:local-diff`）に渡す。プロンプト・停止基準・チケット文脈・過去指摘の履歴は PR gate と同じ。
3. P0/P1・出力不正・失敗は push を拒否。合格は head・merge base・基準版と共に runner プロセスのメモリに記録（run dir のファイルは信用しない）。
4. PR gate は head0・GitHub の merge base・基準版が一致する合格記録があれば codex review を再実行せず再利用する。CI・mergeability・head 一致検査・ブランチ保護は従来どおり。
5. gh シムは PR/Issue の題・本文を同じ通常レビューに通してから送る。
6. Bash ガードでよくある回避（`--no-verify` 等）を拒否。

### PR gate の P0 指摘を受けた改訂

- レビュー本体はフック内ではなく、agent 実行中に runner プロセス内で動くレビューサービスが行う。フック・シムは依頼して回答を待つだけ。合格記録は runner のメモリにだけ置き、agent が書けるファイルを gate は信用しない。
- 送るコミットは push 先へ `ls-remote` して決める（fetch 用 remote の追跡 ref は使わない）。
- 途中コミットごとの変更もレビュー対象にする（修正コミットを足すのではなく未公開コミットを書き換える）。
- `CODEX_REVIEW_UNVERIFIED` が残る結果は合格にしない。
- gh の引数は pflag と同じに読む（複数行の `--body=`、短いフラグの連結、コマンドごとの値付き短フラグ）。`gh api` で `-F k=@file`・`--input` から値を読む指定は拒否。
- push 前レビューごとに専用の出力ファイル名を使う（同じ PR の並行レビューで結果を取り違えない）。


## 改訂 2（gate P0 7件への対応）

- push 前レビューの判定は codex の標準出力（`--json` の最後の agent_message）をメモリで読み、run dir のファイルからは読まない。
- 確度を下げる注記（過去指摘の unverifiable/unconfirmed、履歴欠落など）が付いた合格は push 前では合格にしない。
- push 先に新コミットが無くても、`merge base..head` が空でなければレビューする（公開済みコミット上の新ブランチ）。
- gh シムを許可リスト方式に変更（別名 `pr new`・拡張・未知フラグ `--attach` 等・`--admin` は拒否、`GH_PROMPT_DISABLED=1` で実行、本文は審査済みを stdin で渡す、`pr review` は `--approve` 以外は本文必須）。
- localllm-coder の runner 自身の公開も、ガード外で同じ通常レビューを先に通し、レビューした tree・head と一致する commit だけを push する。

## 検証

- 合成データ（ローカル bare remote・偽 codex・偽 gh・使い捨て vault）で拒否経路（P0・途中コミット・判定不能・タグ）と正常経路（clean・P2・再 push・gh 文面）、PR gate の再利用条件をテスト。
- 既存の review 系テストと runner テストの回帰確認。
- 配備後、実 run で push 前レビューと gate 再利用のログを確認。

## Lean / TLA+

使わない（各 push の判定は独立した入出力関数と記録の一致検索で、順序に依存する状態機械の規則が無い）。仕様は vault の `Projects/task-board-prepush-review/spec.md`。
