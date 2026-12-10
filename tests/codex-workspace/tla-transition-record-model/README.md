# 遷移記録の一本化の TLA+ / TLC による限定検証（BOXP-950）

仕様: Obsidian vault `Projects/task-board-assignment-integrity/spec.md` の「遷移記録の一本化」節（T1〜T8）。
票 1 枚・runner 1 台。遷移記録（開始記録・成立した行き先・連鎖）、カード、票を **別々の変数** にし、runner の書込み
（成立・カード・票・終了）を 1 つずつの手にして、その間の停止・次の lock の再開時確認・本人の操作（helper の再割当て、
lane だけの変更と Done からの再開、「引き継ぎ不可」、【承認】の追加、run 外の手編集）・担当 process の書換え・票→カードの
投影の **順序の全組み合わせ** を調べる。`../tla-handoff-model/` は票とカードを 1 つにまとめていたため、arch#16000 の
codex review 12〜16 回目の指摘（書込みの間の停止 × 本人の操作）を表せなかった。**CI の必須 check ではない**。

| ファイル | 役割 |
|---|---|
| `TaskBoardTransitionRecord.tla` | モデルと性質。`Variant` で仕様どおり・arch#16000 の規則・意図的に外した版を切り替える |
| `run-tlc.sh` | 版 × 性質を全部 TLC にかけ、`expected-<size>.tsv` と比べる（違えば終了コード 1） |
| `expected-small.tsv` / `expected-large.tsv` | 期待する結果（small = 8 手、large = 10 手） |

## 性質

| 性質 | 意味 |
|---|---|
| `NoUnapprovedStart` | 着手する担当は、本人が最後に決めた担当か、成立した遷移の行き先だけ（担当 process が書いた担当・成立前の担当へ戻らない） |
| `ChainBounded` | 本人の最後の担当指示（別の担当の割当て・【承認】の追加）の後に成立した移譲は上限以下（lane だけの変更は指示に数えない） |
| `DoneClears` | Done が成立した後の最初の着手では連鎖が空（本人が同じ担当で再開しても最初の移譲が拒否されない） |
| `CommittedFinal` | 成立した行き先は、書き終えるか本人の新しい rev で終えるまで別の行き先に替わらない（行動の性質） |

## 版と結果（2 担当 + boxp、Limit = 1）

| 版 | 内容 | small（8 手） | large（10 手） |
|---|---|---|---|
| `spec` | T1〜T8 | 4 性質とも成立（140,956 状態） | 4 性質とも成立（485,128 状態） |
| `spec-t4-nosplit` | T4 の「カードと票が食い違えば Blocked」を外した版 | `NoUnapprovedStart` が破れる | `NoUnapprovedStart`・`ChainBounded` が破れる |
| `old-drop` | arch#16000: 成立後に本人の新しい rev が来たら計画と連鎖の項目を捨てて判定し直す | `ChainBounded`・`DoneClears` が破れる | 同じ |
| `old-recheck` | arch#16000: 書く直前に Conditions を読み直し、引き継ぎ不可なら Blocked に差し替える | `CommittedFinal` が破れる | 同じ |
| `old-doneclear` | arch#16000: Done の連鎖の消去が別の書込みで、再開時は Done を計画と見ない | `DoneClears` が破れる | 同じ |
| `old-project` | arch#16000: lock が無ければ開始記録が残っていても票の担当をカードへ写す | `NoUnapprovedStart`・`ChainBounded` が破れる | 同じ |

反例と codex review の対応: `old-drop` の `ChainBounded`（A→B 成立 → 停止 → 本人が B のまま rev を更新 → 再開で A→B が
連鎖から消え B→A が通る）は 15・16 回目の 8834、`DoneClears` は 9659、`old-recheck` は 8613、`old-project` は 16 回目の 1383。

## TLC で見つけて仕様に入れたもの

1. **成立後の書込みの途中に本人の lane だけの更新が入ると、カードと票の担当が食い違ったまま残る**（`spec-t4-nosplit`）:
   A→B を成立させてカードだけ B を書いた後に止まり、本人が helper で lane だけを変える（カード B・票 A、どちらも新しい rev）。
   最初の T4（「本人の指示のまま記録を終える」だけ）では、記録を消した後の投影が票の A をカードへ写し、A が着手した。
   仕様 T4 に「食い違いが残れば Blocked・boxp」を足した。

## 期待値

最初の期待値は TLC を動かす前に仕様とモデルから書いた（1 ファイル）。実行後に変えたのは次の 4 か所で、理由を残す。

- `spec` の `NoUnapprovedStart`: ok と書いたが破れた → 期待値ではなく **仕様を直した**（上の 1.）。直した版を `spec`、
  直す前を `spec-t4-nosplit` として残した。
- `old-recheck` の `ChainBounded`: violated と書いたが ok。差し替えの起きる票には「引き継ぎ不可」が残るので以後の移譲は
  全部拒否され、連鎖は伸びない。予想の誤り。
- `old-project` と `spec-t4-nosplit`（large）の `ChainBounded`: ok と書いたが violated。どちらも `NoUnapprovedStart` の
  反例の続き（誰も決めていない担当が着手すると、その担当は最後の移譲先でないので連鎖が空から数えられる）で、新しい種類ではない。
- `old-recheck` の `NoUnapprovedStart`: 最初の実行で violated だったのはモデルの誤り（旧コードは rev の確認の後でしか差し替え
  ないのに、モデルは確認の前に差し替えていた）。モデルを旧コードに合わせて直し、期待どおり ok。

## 扱わないもの

- 表 3（【承認】付きの直接変更）と連鎖に数えない項目、H1〜H3・H6〜H8、通知・Notes・run summary の書込み（`:apply` の写しとして
  実装テストが受け持つ）、helper がカードと票を別々に書く間の食い違い（helper の 1 回の更新は 1 手）、Done 直後の TODO 判定による
  保留（T6 の後半、実装テスト）、replica の後勝ち同期と別プロセスの同時書込み、rev の偽造。
- lock の性質（`../tla-lock-model/`）。モデルは runner 1 台で、`pc` が idle でない間は着手しない。

## 実行

```bash
./run-tlc.sh --fetch /path/to/dir   # tla2tools.jar v1.8.0（sha256 確認）
JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/dir/tla2tools.jar ./run-tlc.sh small   # 約 1 分（4 workers）
JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/dir/tla2tools.jar ./run-tlc.sh large
```

`TLC_WORKERS`（既定 1）で並列数、`TLC_OUT` でログの置き場所を指定できる。
