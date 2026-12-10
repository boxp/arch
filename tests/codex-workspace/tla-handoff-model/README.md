# 担当の引き継ぎ・移譲の TLA+ / TLC による限定検証（BOXP-826 / BOXP-918）

仕様: Obsidian vault `Projects/task-board-assignment-integrity/spec.md` の「担当の判断による別モデルへの引き継ぎ」節（H 規則）と
「run 終了時の担当引き継ぎ」節。票 1 枚・runner 1 台で、旧 run・Owner の更新（helper の rev 付き更新 / Obsidian の手編集 /
【承認】の登録）・「引き継ぎ不可」の登録・担当 process による票の書き換え・`TASK_BOARD_HANDOFF`・tick・計画停止と再開・
移譲の書込み途中の停止の **順序の全組み合わせ** を調べる。**CI の必須 check ではない**（どの workflow からも呼ばない）。
手元で `run-tlc.sh` を動かす。

| ファイル | 役割 |
|---|---|
| `TaskBoardHandoff.tla` | モデルと性質。`Variant` で仕様どおり・配備中の実装・意図的に壊した版を切り替える |
| `run-tlc.sh` | 版 × 性質を全部 TLC にかけ、`expected.tsv` と比べる（違えば終了コード 1） |
| `expected.tsv` | 期待する結果（下の「期待値の書き方」） |

## 性質

| 性質 | 意味 |
|---|---|
| `NoUnapprovedStart` | 担当 process が自分で書いた担当は、そのまま着手しない |
| `NoSilentRevert` | 終了時の担当が開始時と違うとき、runner は開始時の担当へ戻さない（BOXP-822 型） |
| `HandoffOnlyFormal` | runner が開始時と違う担当を書くのは、Owner の【承認】がある票の直接変更か、H 規則を満たす HANDOFF だけ（BOXP-826 の `HandoffOnlyApproved` を置き換え） |
| `ChainBounded` | 本人の指示（helper 更新・【承認】の追加・run 外の手編集）の間に runner が行う移譲は上限以下 |
| `OwnerWins` | Owner helper の担当指示の後、次に着手するのはその担当だけ（旧 `NoRollback`。run 中の本人の更新は HANDOFF より強い） |

「同時に 2 つの run が無い」「旧 run の完了前に新担当が着手しない」は、run が idle でない間（移譲の行き先を記録して
書き終えるまでを含む）tick が着手しないことでモデルの構造として成り立つ（lock の性質は `../tla-lock-model/` が受け持つ）。

## 版と結果（small = 最大 6 手、2 担当 + boxp + 無効な担当、上限 Limit = 1）

| 版 | 内容 | 結果 |
|---|---|---|
| `spec` | 仕様どおり（実装した規則） | 5 性質とも成り立つ（約 351 万状態） |
| `current` | 配備中の実装（rev の変化だけを見る、再開時に確かめない、HANDOFF なし） | `NoUnapprovedStart`・`NoSilentRevert`・`OwnerWins` が破れる |
| `spec-no-resume-check` | 仕様から「計画停止からの再開時の確認」を抜いた版 | `NoUnapprovedStart`・`OwnerWins` が破れる |
| `bad-nobasis` | 票の直接変更で【承認】を確かめない版 | `HandoffOnlyFormal` が破れる |
| `bad-nochain` | 移譲連鎖の上限を見ない版 | `HandoffOnlyFormal`・`ChainBounded` が破れる |
| `bad-ignore-owner` | 本人指定（引き継ぎ不可・引き継ぎ先）を見ない版 | `HandoffOnlyFormal` が破れる |
| `bad-ext-handoff` | run 中の Owner の rev 付き更新があっても HANDOFF を使う版 | `HandoffOnlyFormal`・`OwnerWins` が破れる |
| `bad-stale-plan` | 書込み途中で止まった移譲を、その後の Owner の更新があっても書き直す版 | `OwnerWins` が破れる |

BOXP-824 案（`proposal`）の版は BOXP-918 で外した（BOXP-826 の README の結果のとおり、すでに退けた案のため）。

## TLC で見つかり仕様に入れたもの

1. （BOXP-826）**Owner の rev 付き更新の後の rev 無し書き換え**: 外部の rev 変化があるときは、その rev と一緒に helper が書いた担当
   と票の担当を比べ、違えば Blocked。あわせて run 中（lock あり）の票をカードへ投影しない。
2. （BOXP-826）**計画停止からの再開**: 停止中の書き換えは完了処理を通らないので、再開時に同じ確認をする。
3. （BOXP-918）**【承認】付きの票の直接変更が連鎖を数え直す**: 最初の実装は「着手した担当が最後の移譲先でなければ本人が
   再割当てした」とみなして連鎖を 0 に戻していた。TLC は「【承認】a, b → a が b へ移譲（1/1）→ b の run 中に票の担当が a へ
   （rev なし、【承認】あり＝表 3）→ a が再び b へ移譲」で上限を超える反例を出した（`ChainBounded`）。表 3 の直接変更は担当
   process の書換えと区別できないので、連鎖を続けたまま行き先だけ替える（数えない）ように仕様と実装を直した。

## 期待値の書き方

`expected.tsv` は TLC を動かす前に仕様とモデルを読んで書いた（BOXP-918 で全行を書き直した）。最初の実行では `spec` を含む
6 版で `ChainBounded` が破れ（上の 3.）、`bad-ext-handoff` の `OwnerWins` が ok だった。前者は期待値ではなく仕様と実装を直した。
後者はモデルの ghost（移譲を書いた時点で Owner の指示の記録を消していた）がモデルの誤りだったので、run 中に Owner の
更新が無かったときだけ消すようにモデルを直した。どちらも期待値は変えていない。

## 扱わないもの

- replica 間の後勝ち同期（Obsidian Sync）、helper と runner が別のロックで書くこと（実際の並行性）。票とカードは 1 つにまとめた。
- 担当 process が票とカードの両方を rev ごと偽造すること、runner root（連鎖の記録）を書き換えること（仕様の外）。
- H1（形式）・H3（起動できる担当・localllm 系の除外・`CODEX_TASK_BOARD_HANDOFF_TARGETS`）・H6（停滞レビュー）・H8（利用枠）:
  1 回の判定の入力なので表のテスト（`task-board-handoff-test.bb`）が受け持つ。
- PR gate・TODO gate・継続予算の上限（予算は表のテストと runner のテストが受け持つ）。上限は Limit = 1 で調べた（2 は状態数のため）。

## 分担

| 検証 | 受け持つこと |
|---|---|
| TLA+（このディレクトリ） | 順序の性質（Owner の更新・無断書換え・HANDOFF・停止と再開・書込み途中の停止の組み合わせ、連鎖の上限） |
| `task-board-handoff-test.bb` | 判定関数（H1〜H8、本人指定、連鎖の数え方、Conditions の読み方）の全列挙 |
| `task-board-runner-test.sh` の `test_handoff_*` | fake agent と実ファイルでの再現（例 1・2・3・8・10、書込み途中の失敗→次 tick で同じ行き先、旧担当が起動しない、継続予算が減りも戻りもしない） |

## 動かし方

```bash
./run-tlc.sh --fetch /tmp/tla            # tla2tools.jar v1.8.0（sha256 確認）
JAVA=/path/to/java TLA2TOOLS_JAR=/tmp/tla/tla2tools.jar ./run-tlc.sh small
```
