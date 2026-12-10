# 家の発言の照合・再送モデル（BOXP-811）

仕様の正本: vault `Projects/kohako-home/delivery-recovery-spec.md`。

`HomeDelivery.tla` は、家の発言 1 件について BFF（送信・照合・取消・手動再試行）と Hermes（停止/復帰、
`runs_idempotency` の予約）とネットワーク（要求・202 の喪失、諦めた後に届く遅れ）の**すべての交互順序**を TLC で調べる。

| 性質 | 意味 |
|---|---|
| `AtMostOneRun` | 1 つの発言から Hermes の run は 1 つまで（二重実行しない） |
| `UnsentIsTrue` | 「未送信」と言った時は Hermes に run が無く、これから届く要求も無い |
| `ReplyFromRun` | 画面の返事は Hermes で終わった run の結果だけ |
| `NeverDone` / `NeverRecoveredAfterLostAck` | 到達の確認（違反 = 返事の回収、202 喪失後の回収が起こりうる） |

壊した版 `NewKeyOnRetry`（再試行で key を変える）・`UnsentOnCancel`（送った可能性があっても取消を未送信と言う）で、
それぞれ `AtMostOneRun`・`UnsentIsTrue` が違反することを `expected.tsv` で固定している。

```sh
./run-tlc.sh --fetch /tmp/tla               # tla2tools.jar v1.8.0（sha256 確認）
JAVA=/path/to/java TLA2TOOLS_JAR=/tmp/tla/tla2tools.jar ./run-tlc.sh          # small
JAVA=/path/to/java TLA2TOOLS_JAR=/tmp/tla/tla2tools.jar ./run-tlc.sh large    # large
```

省くもの: 承認・なでる・現場・通知返信、複数発言の並行（BFF は同時に 1 件だけ）、24 時間の経過、BFF 再起動、
Hermes 再起動による run の中断、本文の違いによる 409。CI の必須 check ではない。
実装との一致は `apps/kohako-studio/bff/src/delivery.test.ts` の列挙した例だけで確かめている（Node の実際の並行は網羅しない）。
