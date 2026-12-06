# Even AI の会話を家の通常会話と分けるモデル（BOXP-1074）

家の BFF が Even AI（Custom Agent）の依頼を家の会話（owner）と別の会話に入れ、送信待ち（busy）を会話ごとにしたうえで、承認が要る操作だけは会話をまたいで 1 つずつにする決まりを、仕様から起こした Lean のモデルです。実装の写しではありません。
仕様は Obsidian の `Projects/kohako-even-g2/custom-agent-spec.md`（spec_feature: `kohako-evenai-custom-agent`）の「家の通常会話と分ける（BOXP-1074）」。

## 決まり（1 文）

発言を受け付けるかは自分の会話の状態だけで決め、承認待ちへの「一度だけ許可」はもう片方の会話で許可済みの操作が実行中なら断る（拒否・停止はいつでも受け付ける）。

状態は会話ごとに idle・running・asking（承認待ち）・approved（一度だけ許可した操作の run が続いている）・denied（拒否した後も run が続いている）。
出来事は、本人の操作（発言 S・許可 A・拒否 D・停止 C）と Hermes の出来事（承認を求める Q・終わる F）。末尾の h/e が家/Even。

## 仕様の規則と定理の対応

| 仕様の規則 | 定理 |
| --- | --- |
| (a) 2 つの会話が同時に approved にならない（どの順でも） | `safe_init`・`safe_step`・`safe_run`・`safe_reachable` |
| (b) 発言が受け付けられるかは自分の会話の状態だけで決まる | `submit_own`・`submit_indep` |
| (c) ある会話の出来事は、もう片方の会話の状態を変えない | `no_interference` |
| (d) 停止はいつでも受け付けて idle にする / 承認待ちの拒否はいつでも受け付ける | `cancel_always`・`deny_asking` |
| 決まり 5: 許可が断られるのは、もう片方が approved の時だけ | `approve_refused_iff` |

## 実装との対応

- `bff/src/app.ts` の `POST messages`（Even は `conversations.evenai`、家は `conversations.owner`）・`POST approvals`（`operation_running` の判定）・`POST requests/{id}/cancel`、`bff/src/conversation.ts` の `busy`（`ignoreOrigin`）。
- `bff/src/evenai-split.test.ts` の「モデルの並び」のテストが、`cases.txt`（長さ 4 までの全並び 730 本と、許可が断られる結果を含む長さ 6 の並び 20 本）を家 BFF の HTTP の入口に流し、各出来事の結果と並びの後の状態を照合する。
- 状態の比べ方: 家 BFF の外から見える形（running・approved・denied はどれも pending、asking は approval、idle は依頼なし・終了）。
- `cases.txt` の 1 行: `並び 結果 家の状態 Even の状態`。結果は ok・busy（429）・running（409 operation_running）・stale（409 approval_stale/approval_conflict）。

3 つの主張は別です: 仕様が正しい / モデルの証明が成り立つ / 実装は、列挙した並びの上でだけモデルと一致した。

## 検査と生成

```sh
lean EvenaiSplitModel.lean                     # 証明の検査
lean --run EvenaiSplitModel.lean > cases.txt   # 出来事の並びの生成
```

CI: `.github/workflows/test-kohako-evenai-split-model.yml`（証明・sorry/公理なし・`cases.txt` が生成結果と同じ）。照合は bff の unit test（Docker build 内）で常に走る。

## 省いたもの

- 実際の並行。家 BFF は 1 process で、承認の判定と記録は同期区間（Node のイベントループで 1 つずつ）。TLA+ は使わない。
- 承認の期限切れ（自動拒否）、Hermes への承認送信の失敗（unknown）、全文を出せない承認（自動拒否）、家 BFF の再起動（unit test の例 6・7 で確かめる）。
- 眼鏡（g2）・検証用・通知返信・なでる・現場、Crystal701 のひとこと（家の会話の busy）。
- 「許可済みの操作が実行中」は、許可した run が終わるか次の承認を求めるまでと近似している（Hermes の道具 1 回ごとの終わりは家 BFF から見えない）。
