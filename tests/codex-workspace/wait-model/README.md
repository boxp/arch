# Waiting レーンと待機記録のモデル（BOXP-883）

Task Board runner の **Waiting レーン（機械で判定できる条件を待つカード）と、その待機記録の sweep** だけを小さなモデルにし、
そこから「操作の並びと、各操作後にこうなっているはず」を機械的に作って、runner の実際の関数に流して比べる。

- 仕様（日本語の規則・具体例・状態の移り変わりの図）の正本: Obsidian vault の `Projects/task-board-waiting-lane/spec.md`（規則 R1〜R12、例 E1〜E16）。
  規則はそこから起こした。実装は「どの関数を呼ぶか」の対応づけにだけ使った。
- 標準の進め方: [../MODELS.md](../MODELS.md)

| ファイル | 役割 | 要るもの |
|---|---|---|
| `WaitModel.lean` | モデル（規則）、定理、手順の生成器 | Lean（版は `../lock-model/lean-toolchain`）。外部ライブラリなし |
| `wait-traces.txt.gz` | 生成済みの手順（深さ 7、164,409 本・1,144,864 手。flag off から始まる 78,235 本と、最初の手 `F` で flag を on にした 86,174 本）。展開後の 1 行 = `操作列\|各操作後の期待` | なし（生成物。手で編集しない） |
| `../task-board-wait-trace-test.bb` | 手順を runner の実関数に再生して比べる | bb だけ |

## モデルが言っていること

票 T（BOXP-1）1 件と依存先の票 D（BOXP-2）1 件。時間の単位 1 は再生で 1 時間。時刻条件は登録の 1 時間後、依存票の期限は 3 時間後。
カードと frontmatter は 1 つにまとめて扱い（分かれる途中状態は runner の単体テストで見る）、rev は払い出しの通し番号。

操作は 19 種: flag `CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY` を on にする `F`（BOXP-903、一度 on にしたら戻さない）、本人入口 `wait-reserve`（時刻だけ・依存票だけ・両方）、時刻の進行、D の Done、sweep、
発火の途中で落ちる sweep 2 種（write-ahead の直後／カードと frontmatter を Ready にした直後）、本人・helper のカード移動（Ready・Blocked・Waiting）、
run の開始（Ready のエージェント担当だけ）、run の Blocked での終了、`wait-cancel`、
同期による登録前の行への一時的な巻き戻し `rb` と記録の Waiting 行への復帰 `rr`（BOXP-903 R6'）、
同期でカードが盤から消える `lo` と元の行に戻る `fo`（BOXP-1273 R6''）。`lost` の間は、カードを動かす操作（登録・移動・開始・取消・巻き戻し）は起きない。

### 規則と定理の対応

| 仕様 | 規則 | 定理 |
|---|---|---|
| R3 / P1 | 1 つの記録による自動の Ready 移動は、途中で落ちて続きから再開しても高々 1 回 | `one_resume_per_record`（不変条件 `Good`） |
| R3 / P2 | sweep が Waiting を Ready へ移すのは条件が全部成立しているときだけ（flag off）。flag on では加えて依存票の期限超過のときだけ | `resume_only_when_met` `resume_only_when_met_or_late` |
| R4' (BOXP-903) | flag on では記録の判定がカードを Blocked へ出さず本人通知もしない。期限超過・条件不成立の記録は担当のまま Ready へ戻る | `owner_only_record_never_blocks` `owner_only_overdue_returns_to_agent` |
| R6' (BOXP-903) | flag on では、登録前の行（レーン・rev・担当）への巻き戻しは settle（巻き戻しを最初に見た時刻より後の sweep）まで記録を終端にせず、カードも動かさず通知もしない。settle を超えたら取消。記録の行へ戻れば再びカードを指す。新しい rev の移動は従来どおり次の sweep で取消 | `rollback_within_settle_keeps_record` `rollback_settled_supersedes` `restore_rearms` `owner_move_then_sweep_supersedes` |
| R6'' (BOXP-1273) | カードが盤になくても票が記録を指していれば、sweep は記録を変えない（条件成立後・期限超過後も発火しない）。消えて戻れば消えなかったのと同じ。消えている間はカード・担当・通知・run を動かさない。票も記録を指さないときは settle を超えて初めて取消 | `lost_card_keeps_record` `lost_and_found_is_invisible` `lost_card_never_moves` `lost_and_disarmed_settles` |
| R4 / P2 | sweep・落ちる sweep・時刻・依存票の完了は run を始めない（期限超過で Blocked へ出しても run は起きない） | `sweep_starts_no_run` |
| R2 | Waiting の票では run は始まらない | `waiting_never_starts` |
| P3 | 落ちずに終わった sweep の後に発火の途中の記録は残らない | `sweep_finishes_firing` |
| P3 / R8 | sweep の後の Waiting は、記録が指しているか、記録なしとして見張られている | `sweep_waiting_is_armed_or_watched` |
| R8 | 見張り開始の後、時刻が進んだ次の sweep で記録なしの Waiting は Blocked へ出る（flag off、または担当が boxp） | `orphan_leaves_waiting` |
| R8' (BOXP-903) | flag on で担当がエージェントなら、記録なしの Waiting は同じ担当の Ready へ戻り、本人通知しない（記録による自動再開には数えない） | `owner_only_orphan_returns_to_agent` |
| R6 / P4 | 本人・helper の移動の後、その時点の記録はもうカードを指さない | `owner_move_disarms` |
| R6 / P4 | カードを指さない記録は sweep で Ready への移動を起こさない | `disarmed_record_does_not_resume` |
| P5 | 1 つの記録による本人通知は高々 1 回。自動再開と期限超過の通知は両立しない | `one_notice_per_record` `resume_and_notice_exclusive` |

定理はどれも **モデルについて** 成り立つ。実装が規則を守ることは定理からは出ない。それを調べるのは手順の再生だけで、範囲は生成した手順まで。

### モデルの操作と実装の対応

差し替えるのは時計（`now`）・保存先（`root` `vault`）・`env`・通知の記録（`record-wait-event!` を数えるだけにする）・発火の途中で落とす点（`wait-fire-checkpoint!`）だけ。

| 記号 | モデルの操作 | 再生時に呼ぶ実装 |
|---|---|---|
| `Rt` `Rd` `Rb` | 本人入口 | `wait-reserve!`（断られたら何もしない） |
| `t` | 時刻 +1 | 時計を 1 時間進める |
| `D` | 依存票の Done | `move-card!` と `update-frontmatter!`（同じ rev） |
| `s` | sweep | `sweep-waits!`（記録の判定 → 記録なしの Waiting の判定） |
| `xa` `xb` | 落ちる sweep | 票 guard と予約 lock の中で `sweep-wait-record!`。`wait-fire-checkpoint!` が `:write-ahead` / `:lane` で例外を投げる |
| `or` `ob` `ow` | 本人・helper の移動 | `move-card!` と `update-frontmatter!`（新しい rev） |
| `S` | run の開始 | Ready か Waiting のカードで `candidate-action` が `:implement` のときだけ、`consume-recheck!` → In Progress（rev は変えない） |
| `E` | run の Blocked での終了 | `move-card!` と `update-frontmatter!`（boxp、新しい rev） |
| `rb` `rr` | 同期の巻き戻しと復帰（BOXP-903 R6'。記録が pending で、`rb` はカードが記録の Waiting 行にあるとき、`rr` は登録前の行にあるときだけ） | `move-card!` と `update-frontmatter!` で記録の `:from`（登録前の行）／記録の Waiting 行へ書き戻す |
| `lo` `fo` | 同期で盤からカードが消える（有効な記録があるときだけ）・戻る（BOXP-1273 R6''） | 盤のファイルから T の行を抜く／同じレーンの見出しの下へ同じ行を戻す。票は触らない |
| `F` | flag on（BOXP-903 R4'/R9'/R6'） | 以後の `env` が `CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on` を返す |
| `C` | 取消（記録が指しているカードだけ動かす: 登録時の rev の Waiting、または発火途中で fired-rev の Ready。本人が別の rev で置いたカードは動かさない） | `wait-cancel!`（既定の Blocked へ） |

観測は 1 操作ごとに `レーン 担当(a/b) 記録の状態 rev(r=登録時/f=発火時/o=登録前/-) 開始数 通知数`。カードが盤にない間は `L-` 記録の状態 `-` 開始数 通知数。

## モデルが扱わないもの

- R6'' のうち、レーンの見出しが欠けた盤（N1）、同じカードが 2 枚ある盤、票ファイルだけ消える場合、`:from` よりさらに古い行への巻き戻り、Notes の 1 行は単体テスト「BOXP-1273 R6''」（仕様 16 章の例 1〜8）で見る。カードが消えている間に本人・helper が票だけを動かす順序もモデルにない（同テストの例 4）。
- R6' の巻き戻しはカードと票の両方が戻る形だけ（モデルはカードと票を 1 つに扱う）。カードだけ戻る実際の形（2026-12-02 01:17 の事故）と settle 10 分の実時間は単体テスト「BOXP-903 R6'」で見る。
- 実時間の長さ（範囲の検査 5 分〜14 日・期限 1 時間〜14 日・記録なしの settle 10 分は単体テスト）、依存票が複数のとき、依存票の票ファイルが消えたとき（R9。flag on の R9' も含め単体テスト「BOXP-903 R9'」）、連続上限（R10）。flag on での期限超過の担当返しが途中で落ちる場合は、通常の発火と同じ write-ahead で、単体テスト「BOXP-903 R4' interrupted/resumed」で見る（モデルの `xa`/`xb` も flag on の手順で通る）。
- 期限超過・依存票消失で Blocked へ渡す途中で落ちる場合（モデルでは 1 手。実装は `blocking` の write-ahead で再開し、単体テスト「R4 interrupted/resumed」で 3 か所の中断を見る）。
- `wait-reserve` の途中で落ちる場合と、記録のない Waiting（R8）を Blocked へ移す途中で落ちる場合、通知の記録の失敗（単体テスト「P1 reserve/orphan/event」）。
- `wait-cancel` の途中で落ちる場合（モデルの取消は 1 手。実装は `cancel` の write-ahead で再開し、単体テスト「wait-cancel interrupted/resumed」で 3 か所の中断を見る。発火の途中（`firing`）の記録への取消が落ちた場合も、sweep は発火を再開せず取消を終える: 単体テスト「wait-cancel of a firing record resumed」）。
- カードと frontmatter が別々に書かれる途中状態（E6 の単体テスト）、Obsidian Sync による行の merge、ファイル書き込みの原子性。
- 本人・helper の移動が sweep の **1 回の書き込みの最中** に入ること。sweep のカード・frontmatter の書き込みは helper と同じ lock の中で「レーンと rev が期待どおりのときだけ」書く（`*expect-card*`）ので、
  割り込みは「書き込みの間」に入ったのと同じになり、それは `xa`/`xb` の後の移動として手順に含まれる。単体テスト「R6: a helper move during the sweep is kept」も見る。
- run の開始の配線（`process-card!` が `:implement` で `consume-recheck!` を呼ぶこと）。再生は `consume-recheck!` を直接呼ぶ。
- 実行候補の選定（`candidate-cards`）。モデルは中断を 1 手で表すので「書きかけの遷移（`reserve`・`cancel`・`blocking` の write-ahead）が残る票を候補にしない」は単体テスト「P1 reserve from Ready interrupted」「wait-cancel written ahead over a fired Ready card」で見る。
- `:from` を持たない旧記録の R6'（BOXP-903 review P1。`:from` 導入前に作った BOXP-883/745/628/888 の再登録分）。実装は「側の rev（`new-rev` の 36 進ミリ秒）が記録の `:board-rev` より古い」を登録前の行とみなす（Owner・helper の移動は必ず新しい rev を書く）。モデルの記録は常に `from` を持つので、この互換判定は入出力関数 `rev-instant` と単体テスト「R6' legacy 例」で見る。
- run の結果から Waiting へ入る経路（R1 の C3〜C6・R10、flag `CODEX_TASK_BOARD_WAITING_LANE`、BOXP-883 S3）。モデルには `enter` 操作を足さなかった: 実装は `wait-reserve` と同じ「`reserve` を write-ahead した記録 → カード → 票 → Notes」（`arm-wait!` を共有）で、モデルの登録 1 手と同じ記録を作る。違いは移動前のレーンが In Progress であることと run の lock があることだけで、lock がある間 sweep は書きかけを終えない（既存の lock 検査）。分類（C2〜C7・R10）は入出力関数として単体テスト「S3 C…」、配線は黒箱テスト `test_waiting_lane_from_run_result`、中断は単体テスト「S3 R1 interrupted」で見る。

## TLA+ を使うか

使わない（BOXP-883 PR1 の時点）。理由: 2 つの runner の sweep は票 guard で直列になり、helper の割り込みは上の「期待どおりのときだけ書く」で書き込みの間に寄せられるので、
残る交互実行は「sweep の各書き込みの間で止まる・他の操作が入る」で、これは `xa` `xb` を含む Lean の手順の再生で全順序を見ている。
S3（run の結果から Waiting へ入る経路）でも使わない: lifecycle commit は票 guard を最後の書き込みまで持ち、sweep も同じ票 guard を取るので両者は直列。commit の途中で runner ごと落ちた場合は、lock の回収後に sweep が `reserve` の書きかけを終える（その間は run の候補にしない）ので、交互実行は既存の「書き込みの間で止まる」に帰着する。

## 検出力（BOXP-883 で測った）

実装にわざと誤りを入れ、深さ 7 の手順の再生で不一致が出るかを見た。

| 誤り | 検出 |
|---|---|
| 発火の再開で fired-rev を作り直す（write-ahead を使わない） | された（42 本） |
| 記録なしの Waiting を見張らず即 Blocked にする／放置する | された（177 本） |
| 成立より先に期限超過を判定する（R5 違反） | された（深さ 7 で 6 本。深さ 6 では出ない） |
| 発火済み側（Ready・fired-rev）を他人の変更と読む | された（42 本） |
| Waiting のカードを開始する（R2 違反） | された（654 本） |
| 開始時に記録を consumed にしない | されない（再生の対象外。上の「扱わないもの」） |

## 手順の作り直し

```sh
cd tests/codex-workspace/wait-model
lean WaitModel.lean                      # 定理の検査（約 1 分）
lean --run WaitModel.lean cover 7 | gzip -n -9 > wait-traces.txt.gz
cd ../../..
bb tests/codex-workspace/task-board-wait-trace-test.bb   # 約 2〜3 分
```
