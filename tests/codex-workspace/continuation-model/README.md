# 自動継続の進展と停滞のモデル（BOXP-1200）

Task Board runner の **継続 run ごとの数え（無進展・仮説検証・外の確認なし・レビューで戻した回数）と停滞関門・`stagnation-stop`** だけを
小さなモデルにし、そこから「操作の並びと、各操作後にこうなっているはず」を機械的に作って、runner の実際の関数に流して比べる。

- 仕様の正本: Obsidian vault の `Projects/task-board-continuation-policy/spec.md`（6 章の判定順 1〜8、7 章の関門、8 章の受領、5 章の本人の入力・依存票の完了）。
  規則はそこから起こした。実装は「どの関数を呼ぶか」の対応づけにだけ使った。
- 標準の進め方: [../MODELS.md](../MODELS.md)

| ファイル | 役割 | 要るもの |
|---|---|---|
| `ContinuationModel.lean` | モデル（規則）、定理、手順の生成器 | Lean（版は `../lock-model/lean-toolchain`）。外部ライブラリなし |
| `continuation-traces.txt.gz` | 生成済みの手順。展開後の 1 行 = `操作列\|各操作後の期待` | なし（生成物。手で編集しない） |
| `../task-board-continuation-trace-test.bb` | 手順を runner の実関数（`continuation-step`・`continuation-owner-reset`）に再生して比べる | bb だけ |

閾値は既定値（無進展 3、無進展と仮説検証 5、外の確認なし 16、レビューで戻す 2 回、関門を通れない 2 回）。

## 規則と定理の対応

定理はどれも **モデルについて** 成り立つ。実装が規則を守ることは定理からは出ない。それを調べるのは手順の再生だけで、範囲は生成した手順まで。

| 仕様（14 章の性質） | 定理 |
|---|---|
| (1) 進展の記録と外の確認が続く限り、回数だけでは停止にならない | `progress_with_check_keeps_going` `progress_with_check_resets` `progress_with_check_never_stops` |
| (2) 進展も外の確認も本人の入力もない並びは、止まっていないどの状態からでも 5 回以内に停止に至る | `stuck_stops_within_five`（`pot_le_five` `stuck_progresses` `stuck_stops_within_pot`） |
| (3) 1 回の run で戻すのは多くて 1 回、一区切りで 2 回まで。受領のない run は戻した回数を増やさない | `countStep_reviews` `reviews_bounded` `no_receipt_no_review` |
| (4) Waiting・開始保留・中断は数えを変えない | `wait_keeps` |
| (5) 同じ run を 2 回流しても結果が同じ | `same_run_once` |
| 停止した票は本人の入力まで止まったまま | `stopped_stays` |

## モデルの操作と実装の対応

| 記号 | 意味 | 再生時に呼ぶ実装 |
|---|---|---|
| `P` `H` `N` | 区分が進展・仮説検証・進展なし（外の確認なし） | `continuation-step`（`:class`） |
| `Px` `Hx` `Nx` | 同上で外の確認あり | `:external? true` |
| `Nd` | 依存票の完了で再開した run（進展なし） | `:dep? true` |
| `Nr` `Pr` | 新しい停滞レビューの受領がある run | `:receipt` に毎回新しいレビュー id |
| `Nh` `Hh` | 停滞レビューが開いている・未受領・走査に失敗 | `:review-hold? true` |
| `O` | 本人が Blocked から担当を戻す | `continuation-owner-reset` |

各操作の後に比べるもの: `無進展.仮説検証.外の確認なし.戻した回数.関門(通れなかった回数 か -).停止(S か c)`。
止まった票（`S`）の run は始まらないので、再生では `O` まで何も呼ばない（モデルの `runStep` も止まった票では何もしない）。

## モデルが扱わないもの（この方式では見つけられない）

- **区分と外の確認の読み取り**（レビュー票そのもので走査に失敗したときに止めない分岐 `:review-unknown?` を含む）: 進展記録の文字列の解釈（`progress-class`、同文の判定）、PR の head・merge・段階・TODO の比較（`continuation-observe`）、
  レビュー票と Notes の走査（`continuation-facts`）。これらは `../task-board-continuation-policy-test.bb` が仕様 13 章の例で見る。
- **状態ファイルの読み書き**（`continuation-state.edn`、`summary.edn` からの復元＝数えと判定済みレビュー・既出 head・直近の記録、読めないファイルの退避）と方針の切り替え（`count`・`observe`・`progress`）。同じく単体テストと e2e（`task-board-runner-test.sh` の `test_continuation_progress_policy_end_to_end`）。
- **TODO 保留の連続**（9 章、`consume-todo-hold!`）と Blocked への遷移・イベント・文面。単体テスト・e2e が見る。
- **同時実行**。数えは `with-gate-failure-budget-lock` の中で 1 回だけ書く。排他そのものは対象外。TLA+ は使わない（新しい process・再送・割り込み再開を足さず、終了処理の 1 区間でだけ書くため。仕様 14 章）。
- **同じ run id の 2 回目**は手順に入れない（`same_run_once` と単体テスト `n10` が見る）。
- **同じレビューの受領を 2 回**は手順に入れない（毎回新しい id）。単体テスト `n11` が見る。
- 手順の長さは **最長 20 手**（閾値の 1 つ上で同一視した状態の幅優先。外の確認なし 16 連続まで届く長さ）。それより長い並びでだけ出る違いは見つからない。

## 手順の生成（再現）

```sh
cd tests/codex-workspace/continuation-model
cp ../lock-model/lean-toolchain .   # elan を使う場合だけ（コミットしない）
lean ContinuationModel.lean                                            # 定理の検査（通れば何も出ない）
lean --run ContinuationModel.lean cover 20 | gzip -n -9 > continuation-traces.txt.gz   # 31,373 本・367,722 操作
bb ../task-board-continuation-trace-test.bb                            # 再生（Lean 不要。数秒）
```

## CI

再生は `task-board-runner-test.sh` の case `test_continuation_model_replay` として動く（`docker/codex-workspace/task-board/**` を変える PR で必ず通る）。
定理の検査と生成物の一致を `test-task-board-lock-model.yml` の `models=`・`tests=` に足すのは CI 定義の変更（本人の確認が要る）なので、後続の PR で行う。
