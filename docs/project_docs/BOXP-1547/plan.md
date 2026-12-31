# BOXP-1547: codex-workspace の自動更新を、作業の切れ目に寄せる（runner 側）

仕様の正本は vault `Projects/codex-workspace-restart/spec.md` の「更新を作業の切れ目に寄せる」（R7〜R17）。
背景・実測・案の比較・本物の Argo CD での確認は boxp/lolice の同名の文書にある。

## 目的

自動更新のたびに Pod が作り直され、動いている run が切れる（2026-12-14〜12-31 に 132 回の入れ替えで 318 回）。
ふだんの更新だけを切れ目に寄せる。全員が空くのを待たない。無期限に延ばさない。急ぐ更新、再開、排他はそのまま。

## runner がする事

1. **門に答える**（`runner/17-rollout-gate.bb`）。30 秒ごとの見回りで、Argo CD の同期の途中に立つ Job
   `codex-workspace-rollout-gate` に「待て」「開け」「新しい版に譲れ」のどれかを答える。
   - 1 時間までは動いている run が 0 本、1 時間からは 1 本以下、3 時間からは 2 本以下、4 時間で必ず開ける。
   - Pod の替わらない変更、手で始めた同期、急ぎの依頼は待たせない。
   - もっと新しい画像が来たら、古い方は入れずに譲る。待ち時間は数え直さない。
   - 門の後に新しい commit が入り、最新の版なら Pod が替わらない時（変更が取り消された時など）も、入れずに譲る。最新の版の門はすぐ開く。
2. **開けた後は新しい run を始めない**（最長 5 分）。先に記録し、それから開ける。
3. **再起動の後は、中断した票から始める**（最長 2 分）。PR の予約をほかの票に取られる前に取り戻す。
4. **急ぎの入口**: `task_board_runner.bb rollout-gate-open --by 名前 --reason 理由`。状態は `rollout-gate-status`。
5. **プロンプト**: codex-workspace 自身の反映を run の中で待たず、`waiting` で終えるよう 1 行足す。

runner が答えない時（落ちている、Kubernetes に届かない、古い版）は、門が 5 分で自分で開く。
門が無ければ、runner は見回りごとに 1 回尋ねるだけで、何もしない。

## 権限と安全

- 足した権限・トークン・費用は無い。前からある読み取りと、自分の namespace での `pods/exec` だけを使う。
- 門に触るのは本番の `loop` だけ（既定の root で、`--ticket` 無し）。試験や手で動かした `tick` は触らない。
- 答えを出せない失敗は、全部「門が自分で開く」側に倒れる。

## 仕様から実装まで

| 段 | 物 |
| --- | --- |
| Lean のモデル（1 回の判断、定理 13 本） | `tests/codex-workspace/rollout-gate-model/` |
| TLA+ のモデル（実行器・門・Argo CD の割り込み、性質 4 つ、外した版 6 つ） | `tests/codex-workspace/tla-rollout-gate-model/` |
| 手順の再生（36,618 本） | `tests/codex-workspace/task-board-rollout-gate-trace-test.bb` |
| 仕様の例の試験（24 件。応答は本物の Argo CD v3.6.7 から採った物） | `tests/codex-workspace/task-board-rollout-gate-test.bb` |

TLA+ で見つけて直した事: 「開けた」と記録した直後に runner が落ちて数分後に戻ると、開始止めの 5 分が、門が実際に開く前に切れる。
同じ門に送り直すたびに数え直す事にした。

コードレビューで見つけて直した事: 待っている変更が取り消されると、Argo CD の画面では差が無く見えるのに、門を開ければ Pod が替わる
（差は最新の commit と比べた物で、待っている同期はまだ古い変更を持つ）。同期の commit と、比べた commit が同じ時だけ「替わらない」と決め、
違う時は最新の版に譲る事にした。

## 反映

boxp/lolice の門の PR を先に入れる。この PR はその後に merge する。
この変更の反映その物は、門が 5 分で自分で開いて入る（前の runner は門を知らないため）。

戻す時は、lolice の `kustomization.yaml` から `rollout-gate.yaml` を外す。runner は変えなくてよい。
