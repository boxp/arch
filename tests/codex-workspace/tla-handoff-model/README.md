# run 終了時の担当引き継ぎの TLA+ / TLC による限定検証（BOXP-826）

仕様: Obsidian vault `Projects/task-board-assignment-integrity/spec.md` の「run 終了時の担当引き継ぎ」節。
票 1 枚・runner 1 台で、旧 run・Owner の更新（helper の rev 付き更新 / Obsidian の手編集 / 【承認】の登録）・
担当 process による票の書き換え・`TASK_BOARD_HANDOFF`・tick・計画停止と再開の **順序の全組み合わせ** を調べる。
**CI の必須 check ではない**（どの workflow からも呼ばない）。手元で `run-tlc.sh` を動かす。

| ファイル | 役割 |
|---|---|
| `TaskBoardHandoff.tla` | モデルと性質。`Variant` で仕様どおり・配備中の実装・BOXP-824 案・意図的に壊した版を切り替える |
| `run-tlc.sh` | 版 × 性質を全部 TLC にかけ、`expected.tsv` と比べる（違えば終了コード 1） |
| `expected.tsv` | 期待する結果（下の「期待値の書き方」） |

## 性質

| 性質 | 意味 |
|---|---|
| `NoUnapprovedStart` | 担当 process が自分で書いた担当は、そのまま着手しない |
| `NoSilentRevert` | 終了時の担当が開始時と違うとき、runner は開始時の担当へ戻さない（BOXP-822 型） |
| `HandoffOnlyApproved` | runner が開始時と違う担当を書くのは、Owner の【承認】「引き継ぎ先: X」がある X だけ |
| `NoRollback` | Owner helper の担当指示の後、次に着手するのはその担当だけ |

「同時に 2 つの run が無い」「旧 run の完了前に新担当が着手しない」は、run が idle でない間 tick が着手しない
ことでモデルの構造として成り立つ（lock の取得・回収そのものの性質は `../tla-lock-model/` が受け持つ）。

## 版と結果（small = 最大 6 手、2 担当 + boxp + 無効な担当）

| 版 | 内容 | 結果 |
|---|---|---|
| `spec` | 仕様どおり（実装した規則） | 4 性質とも成り立つ（約 123 万状態） |
| `current` | 配備中の実装（rev の変化だけを見る、再開時に確かめない） | `NoUnapprovedStart`・`NoSilentRevert`・`NoRollback` が破れる |
| `proposal` | BOXP-824 案 R1（rev 無しの担当変更を新担当へ渡す） | `NoUnapprovedStart`・`HandoffOnlyApproved`・`NoRollback` が破れる |
| `spec-no-resume-check` | 仕様から「計画停止からの再開時の確認」を抜いた版 | `NoUnapprovedStart`・`NoRollback` が破れる |
| `bad-nobasis` | 仕様から【承認】の確認を抜いた版 | `HandoffOnlyApproved` が破れる |

## TLC で見つかり仕様に入れたもの

1. **Owner の rev 付き更新の後の rev 無し書き換え**: 最初の版の仕様は「外部の rev 変化があれば superseded（何も書かない）」
   だった。TLC は「run 中に Owner が helper で更新（担当は同じ）→ 担当 process が票の担当を書き換え → 完了」で、
   書き換えた担当が着手する反例を出した（`NoUnapprovedStart` / `NoRollback`）。仕様を「外部の rev 変化があるときは、
   その rev と一緒に helper が書いた担当（カードの `assignee::`）と票の担当を比べ、違えば Blocked」に直した。
   あわせて、BOXP-814 の票→カード投影が run 中（lock あり）の票を写さないようにした（写すとカード側も書き換わる）。
2. **計画停止からの再開**: 停止中の書き換えは完了処理を通らないので、再開時に同じ確認をする（`spec-no-resume-check` が反例）。

## 期待値の書き方

`expected.tsv` は TLC を動かす前に仕様とモデルを読んで書いた。動かした後に変えたのは次の 3 行だけで、
どれも反例を読んで実際の不具合（上の 1. の型）と確かめてから変えた: `current NoRollback`・`proposal NoRollback`・
`spec-no-resume-check NoRollback`（ok → violated）。`spec` の 4 行は最初から ok と書いた。最初の仕様のモデルでは TLC が破れを出したので（上の 1.）、期待値ではなく仕様を直して ok にした。

## 扱わないもの

- replica 間の後勝ち同期（Obsidian Sync）、helper と runner が別のロックで書くこと（実際の並行性）。票とカードは 1 つにまとめた。
- 担当 process が票とカードの両方を rev ごと偽造すること（runner には Owner の helper 更新と区別できない。仕様の外）。
- PR gate・TODO gate・継続予算の上限（予算は表のテストと runner のテストが受け持つ）。

## 動かし方

```bash
./run-tlc.sh --fetch /tmp/tla            # tla2tools.jar v1.7.4（sha256 確認）
JAVA=/path/to/java TLA2TOOLS_JAR=/tmp/tla/tla2tools.jar ./run-tlc.sh small
```
