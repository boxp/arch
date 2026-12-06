# BOXP-1074: Even AI を kohako-home の通常会話表示と送信待ちから分離する

## 背景
BOXP-1040 A'（arch 家 BFF）では Even AI 発の依頼を家の会話（owner）の `submit` に入れていたため、
- 送信待ち（busy）を家と共有し、Even の応答中・承認待ちに家で送ると 429 になる
- 家の `conversation/transcript` の `active` に Even の依頼が出て、家の画面が追従し送信欄が止まる
状態だった。BOXP-1072 で本人は「別々の会話のまま」を選び、合流はしない（BOXP-1072 CD-01）。

## 方針
1. 家 BFF に Even 専用の会話（prefix `kohako-web-evenai`、保存ファイル `conversations-kohako-web-evenai.json`）を足し、Even の依頼はそこへ入れる。Hermes の session 名は従来と同じ形 `kohako-web-evenai-<開始時刻>`（gate の規則は変えない）。
2. 家の会話は分ける前に入った Even 発（旧方式）を追跡だけ続け、busy・進行中には数えない（`ignoreOrigin: 'evenai'`）。
3. 承認・停止の導線: `GET evenai/approvals`（owner だけ）で Even の承認待ちだけを返し、家の画面の別欄「Even AI の確認待ち」で 許可・拒否・停止。既存の `POST approvals` / `POST requests/{id}/cancel` を使う（owner だけ）。
4. 危険操作の排他: もう片方の会話で一度だけ許可した操作の run が続いている間は、許可を 409 `operation_running` で断る（拒否・停止は常に可）。
5. 家の画面は Even の依頼を追従しない（古い BFF が返しても無視）。

## 対象外
合流・履歴の取り込み・削除・対外転送、新しい権限、旧経路（段階3）撤去、adapter（even-g2-lab）の 429 文言の変更。

## 検証
- 仕様: vault `Projects/kohako-even-g2/custom-agent-spec.md`「家の通常会話と分ける（BOXP-1074）」
- Lean: `apps/kohako-studio/bff/contract/evenai-split-model/`（2 会話の状態機械。(a)〜(d) をどの順でも証明、750 本の並びを実装に照合）
- TLA+: 使わない（家 BFF は 1 process・判定は同期区間。順序の全組合せは Lean の並びで見る）
- unit test: `bff/src/evenai-split.test.ts`・`bff/src/evenai.test.ts`・`web/src/home/evenai-approvals.test.ts`・`web/src/home/sync.test.ts`
- 配備後: 合成発言で Even 実行中/承認待ちの家送信と応答、履歴分離、承認/停止、再接続を確認
