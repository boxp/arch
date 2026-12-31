# 更新の門のモデル（BOXP-1547）

codex-workspace のふだんの更新を作業の切れ目に入れるために、runner が見回り 1 回ごとに出す答え（待て・開け・譲れ）と、
ファイルに残す状態だけを小さなモデルにし、そこから「見えたものと、その後にこうなっているはず」を機械的に作って、runner の実際の関数に流して比べる。

- 仕様の正本: Obsidian vault の `Projects/codex-workspace-restart/spec.md`（R8〜R10・R12〜R14）。
  規則はそこから起こした。実装は「どの関数を呼ぶか」の対応づけにだけ使った。
- 標準の進め方: [../MODELS.md](../MODELS.md)
- 実行器・門・Argo CD の割り込みは [../tla-rollout-gate-model/](../tla-rollout-gate-model/README.md) が見る。

| ファイル | 役割 | 要るもの |
|---|---|---|
| `RolloutGateModel.lean` | モデル（規則）、定理、手順の生成器 | Lean（版は `../lock-model/lean-toolchain`）。外部ライブラリなし |
| `rollout-gate-traces.txt.gz` | 生成済みの手順。展開後の 1 行 = `見えたもの=>答えと状態` を `;` でつないだ物 | なし（生成物。手で編集しない） |
| `../task-board-rollout-gate-trace-test.bb` | 手順を runner の実関数 `rollout-gate-step` に再生して比べる | bb だけ |

## 規則と定理の対応

定理はどれも **モデルについて** 成り立つ。実装が規則を守ることは定理からは出ない。それを調べるのは手順の再生だけで、範囲は生成した手順まで。

| 仕様 | 定理 |
|---|---|
| R8: 4 時間で、何本動いていても必ず開ける | `limit_opens` |
| R8・R10・R13: 開けるのは、決めた理由がある時だけ | `open_has_reason` |
| R8: 1 時間までは、動いている回があるうちは開けない | `first_hour_waits_for_idle` |
| R9: 待つ間は、新しい回の開始を止めない | `waiting_never_holds_starts` |
| R12: 待ち時間は数え直さない | `clock_never_restarts` |
| R12: もっと新しい画像が来ている間は、切れ目でも古い方を入れない。同じ画像の門が何度立っても譲る（例外は 4 時間・急ぎ・手で始めた同期） | `older_image_always_gives_way` |
| R12: 譲るのは、もっと新しい画像が来た時と、最新の版なら Pod が替わらない時だけ | `gives_way_with_reason` |
| R10: 「Pod は替わらない」として開けるのは、門の待つ同期が最新で、差が無い時だけ | `no_restart_is_sure` |
| R14: 開けた見回りでは、必ず開始を止める | `open_holds_starts` |
| R14: 開始を止めるのは、最後に「開けた」と送ってから 5 分の間、同じ Pod だけ | `start_hold_is_short` |
| R14: 途中で落ちても、同じ門には同じ答えを送り直す | `resend_same` |
| R11 の前提: 読めない見回りは、何も決めず、記録も変えない | `unreadable_changes_nothing` |

## 行の読み方

`見えたもの` = `今の分,実行器の Pod,動いている回,門,印`。門は `番号.画像.立った分`、`-`（無い）、`?`（読めない）。
印は `r`（最新の commit と比べて Deployment に差がある）`s`（門の待つ同期は、その commit より古い）`n`（もっと新しい画像がある）`m`（人が手で始めた同期）`u`（急ぎの依頼から 60 分以内）。

`答えと状態` = `答え.理由,開始を止めるか（H）,始まりの分,送った答え（門.答え.理由.分.Pod.Pod が替わるか）`。

手順は「まわりの出来事を 1 つ起こしてから見回り 1 回」を 1 手とする。出来事は、門が立つ・替わる・終わる、新しい画像が来る、
待っている変更が取り消される、Pod が替わる（更新で・別の理由で）、急ぎの依頼、時間が区切りの 1 分前・区切りまで進む、など（`events`）。

## モデルが扱わないもの（この方式では見つけられない）

- **Kubernetes と Argo CD の応答の読み取り**（`read-rollout-gate`・`rollout-app-facts`）、門の Pod への書き込み、状態ファイルの読み書き、
  見回り全体の中での順番、再起動の後に中断した票から始める決まり（R15）、試験や手動の `tick` が門に触らない事（R17）。
  `../task-board-rollout-gate-test.bb` が、本物の Argo CD v3.6.7 から採った応答（`../fixtures/rollout-gate-argocd-v3.6.7.json`）と、仕様の例で見る。
- **門の Pod の側**（5 分・5 時間で自分で開く、譲って終わる）。boxp/lolice の `tests/codex-workspace/test_rollout_gate.py` が台本を実際に動かして見る。
- **割り込み**。見回り 1 回は一瞬で終わるとする。実行器が途中で落ちる時などは TLA+ のモデルが見る。
- 手順の長さは **最長 4 手**（同じ状態をまとめた幅優先）。それより長い並びでだけ出る違いは見つからない。
  深さは、判断の関数を 1 か所ずつ壊した 30 通りが全部見つかる、いちばん浅い所にした（深さ 3 では 2 通りを見逃す）。

## 手順の生成（再現）

```sh
cd tests/codex-workspace/rollout-gate-model
lean RolloutGateModel.lean                                            # 定理の検査（通れば何も出ない）
lean --run RolloutGateModel.lean cover 4 | gzip -n -9 > rollout-gate-traces.txt.gz   # 36,127 本・見回り 138,770 回
bb ../task-board-rollout-gate-trace-test.bb                           # 再生（Lean 不要。数秒）
```

## CI

再生は `task-board-runner-test.sh` の case `test_rollout_gate_model_replay` として動く（`docker/codex-workspace/task-board/**` を変える PR で必ず通る）。
定理の検査と生成物の一致を `test-task-board-lock-model.yml` の `models=`・`tests=` に足すのは CI 定義の変更（本人の確認が要る）なので、この PR では足していない。
