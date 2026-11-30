# Task Board 通知の再配送の TLA+ / TLC による検査（BOXP-844）

配送係（`docker/codex-workspace/task-board/task_board_events.bb`）・Hermes（受付と処理、再起動あり）・
送信 gate（lolice `argoproj/hermes-agent/plugins/boxp-notify`）の 3 者を、**通知 1 件** について
TLC で全ての交互実行を調べる。

- 仕様（現行）: vault の `Projects/task-board-events/spec.md`（規則 A・B・C）
- 計画と記録: [docs/project_docs/BOXP-844/plan.md](../../../docs/project_docs/BOXP-844/plan.md)
- **CI の必須 check ではない**（どの workflow からも呼ばない）。手元で `run-tlc.sh` を動かす。

| ファイル | 役割 |
|---|---|
| `NotifyRedelivery.tla` | モデルと性質。BOOLEAN 定数で「実装」「変更前」「意図的に壊した版」を切り替える |
| `run-tlc.sh` | 版 × 性質を全部 TLC にかけ、`expected.tsv` と比べる（違えば終了コード 1） |
| `expected.tsv` | 期待する結果。**TLC を動かす前に**仕様とモデルを読んで書いたもの |

```sh
JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh small   # 再配送 1・送信 2・再起動 2・応答消失 1
JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh large   # 再配送 2・送信 3・再起動 3・応答消失 2
```

## 版

| 版 | 送り直しで本文が変わる (A) | 再配送は派生 id (B4) | 取り置き印と猶予 (B5) | 回収不能を知らせる (C) |
|---|---|---|---|---|
| `impl`（この票の実装） | × | ○ | ○ | ○ |
| `before`（変更前の実装） | ○ | × | × | × |
| `bad-change-body` | ○ | ○ | ○ | ○ |
| `bad-same-id` | × | × | ○ | ○ |
| `bad-no-claim` | × | ○ | × | ○ |
| `bad-no-report` | × | ○ | ○ | × |

## 性質

| 名前 | 中身 | 種類 | timeout |
|---|---|---|---|
| `NoDoubleDelivery` (N1) | 返答の送信と朝のまとめを合わせて、届くのは高々 1 回 | 不変条件 | 処理中にも来る |
| `NoSilentLoss` (N2) | 終わった通知は、届いたか、回収不能を知らせたかのどちらか | 不変条件 | 処理中にも来る |
| `ReportOnlyIfUndelivered` (N3) | 回収不能を知らせたなら、その通知は届いていない（知らせた後にも届かない） | 不変条件 | 処理中にも来る |
| `EventuallySettled` (N5) | いつか終わる | 進行性（公平性つき） | 処理中にも来る |
| `DeliveredDespiteOneRestart` (N4) | 再起動が 1 回までなら必ず届く | 進行性（公平性つき） | 処理が止まってから |

N4 だけは「handle timeout（30 分）は処理が終わるか切れるまで来ない」とする版（`SlowProcessing = FALSE`）で調べる。
処理中に timeout が来てよいとすると、最後の再配送の処理中に timeout が来て「回収不能」と知らせる（その後の返答は
取り置きで保留される）手順があり、これは N3 のとおり安全側だが N4 は成り立たない。

## 結果（small・large とも `expected.tsv` と一致）

| 版 | N1 | N2 | N3 | N5 | N4 |
|---|---|---|---|---|---|
| `impl` | ok | ok | ok | ok | ok |
| `before` | ok | **違反** | ok | ok | **違反** |
| `bad-change-body` | ok | ok | ok | ok | **違反** |
| `bad-same-id` | ok | ok | ok | ok | **違反** |
| `bad-no-claim` | **違反** | ok | ok | ok | ok |
| `bad-no-report` | ok | **違反** | ok | ok | ok |

状態数: small の `impl` 1,968（N4 は 285）、large の `impl` 26,967（N4 は 1,156）。

反例の読み方（small）:
- `before` × N2: 受付 → 再起動で中断 → 同じ id の再配送は duplicate で何も動かない → 再配送を使い切って黙って終わる（BOXP-815 の型）。
- `bad-change-body` × N4: 受付後に応答が消える → 再起動で中断 → 本文の違う送り直しが conflict → 送信を使い切る（BOXP-815 の 503 の型）。
- `bad-no-claim` × N1: 遅い元の処理が動いている間に派生 id が届き、そのあと元の返答も送られる。

## モデルが扱わないもの

- vault の同期の遅れ（取り置き印と受領記録は即座に見えるとする。実装は猶予 300 秒がそれより長いことを前提にする）。
  実装はこの前提を補うため、回収不能の知らせでも取り置き印のあと猶予を待って受領記録を見直す（C12、黒箱テスト `test_lost_report_waits_for_the_claim_grace`）。
- 配送係の 1 歩の途中での停止（派生 id を書いて元を superseded にする前など）。モデルでは再配送は 1 歩で原子的に起きる。途中停止からの再開（規則 6）は黒箱テスト `test_redelivery_resume_ignores_a_late_hold` が見る。
- 受領記録 `uncertain`、エージェントの [SILENT]、朝のまとめ自身の送り直し・再配送（1 手の「取り置きして送る」に縮めた）。
- 通知が複数あるとき、Hermes が送信の予算（約 6 時間）より長く止まるとき（止まっている間は送らずに待つとした）。
- 本当の並行。実装の再生テストもない（実装との一致は黒箱テスト `task-board-events-test.sh` の代表手順だけ）。

## 分担

- TLA+: 配送係・Hermes の再起動・遅い処理・gate の交互実行での安全性（N1〜N3）と進行性（N4・N5）。
- 黒箱テスト（`tests/codex-workspace/task-board-events-test.sh`）: 実装が、同じ本文の送り直し・取り置き → 派生 id・
  猶予中の記録の優先・回収不能の家への 1 回の通知・過去の event を知らせないことを満たす。
- gate の check（lolice `boxp_notify_check.py`）: 取り置き印 `redelivery`・`lost` の id の返答を送らず、家にも写さない。
- Lean: 使わない（1 操作ずつの規則は reconcile の分岐で、黒箱テストで直接見る。順序の問題は TLA+ が担う）。
