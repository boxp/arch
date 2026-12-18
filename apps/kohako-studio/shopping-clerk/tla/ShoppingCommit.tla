---------------------------- MODULE ShoppingCommit ----------------------------
\* BOXP-1303: 買い物代行の「確定」（vault Projects/kohako-shopping-delegation/spec.md の決まり 15・16・19〜21、M9）。
\* 承認済みの注文案 1 つに、確定の頼みが 2 つ（端末 2 台・二度押し）来る。店の受け口には待ち時間があり、
\* 待っている間に停止・承認の期限切れ・もう一方の確定が割り込める。申込を押したあと接続が切れると、
\* ブラウザは MaxAttempts 回まで同じ申込を自分で送り直す。
\*
\* 版を切り替える定数:
\*   Serialized  台帳の操作を 1 つずつ行う（決まり 19）。停止は待たない（決まり 20）
\*   Recheck     「確定中」を保存する直前に、停止・期限・承認済みのままかを確かめ直す（決まり 20）
\*   MaxAttempts ブラウザが 1 つの申込を店に届ける最大の回数（M9 は 1。Firefox の既定では 2 以上になりうる）
EXTENDS Naturals

CONSTANTS Serialized, Recheck, MaxAttempts

Callers == {"c1", "c2"}
None == "none"

VARIABLES
    order,      \* 注文案: approved / committing / placed / unknown / cancelled
    stopped,    \* 停止スイッチ
    expired,    \* 承認の期限が過ぎた
    lock,       \* 台帳の操作を持っている確定（Serialized のときだけ使う）
    pc,         \* 確定ごとの進み: idle / checked / read / waiting / done
    attempts,   \* 確定ごとの、ブラウザが店へ申込を届けた回数
    submits,    \* 店に届いた申込の総数
    pressedWhileStopped, \* 停止のあとに押された申込があった（見張り）
    pressedExpired       \* 期限の切れた承認で押された申込があった（見張り）

vars == <<order, stopped, expired, lock, pc, attempts, submits, pressedWhileStopped, pressedExpired>>

Init ==
    /\ order = "approved"
    /\ stopped = FALSE
    /\ expired = FALSE
    /\ lock = None
    /\ pc = [c \in Callers |-> "idle"]
    /\ attempts = [c \in Callers |-> 0]
    /\ submits = 0
    /\ pressedWhileStopped = FALSE
    /\ pressedExpired = FALSE

Release(c) == lock' = IF Serialized THEN None ELSE lock

\* 確定を始める: 台帳の操作を取り（Serialized）、承認済み・停止なし・期限内を確かめる。
\* 期限切れの承認はここで中止になる（実装の sweep）。
Begin(c) ==
    /\ pc[c] = "idle"
    /\ (Serialized => lock = None)
    /\ IF order = "approved" /\ ~stopped /\ ~expired
          THEN /\ pc' = [pc EXCEPT ![c] = "checked"]
               /\ lock' = IF Serialized THEN c ELSE lock
               /\ UNCHANGED order
          ELSE /\ pc' = [pc EXCEPT ![c] = "done"]
               /\ order' = IF order = "approved" THEN "cancelled" ELSE order
               /\ UNCHANGED lock
    /\ UNCHANGED <<stopped, expired, attempts, submits, pressedWhileStopped, pressedExpired>>

\* 店の受け口の返事（規約・最終確認画面の読み直し・偽 Link）を待って受け取る。この前後に他の操作が割り込める。
Read(c) ==
    /\ pc[c] = "checked"
    /\ pc' = [pc EXCEPT ![c] = "read"]
    /\ UNCHANGED <<order, stopped, expired, lock, attempts, submits, pressedWhileStopped, pressedExpired>>

\* 「確定中」を保存して申込を 1 度押す。実装では保存と押す呼び出しの間に待ちがないので 1 手。
Press(c) ==
    /\ pc[c] = "read"
    /\ IF Recheck => (order = "approved" /\ ~stopped /\ ~expired)
          THEN /\ order' = "committing"
               /\ pc' = [pc EXCEPT ![c] = "waiting"]
               /\ attempts' = [attempts EXCEPT ![c] = 1]
               /\ submits' = submits + 1
               /\ pressedWhileStopped' = (pressedWhileStopped \/ stopped)
               /\ pressedExpired' = (pressedExpired \/ expired)
               /\ UNCHANGED lock
          ELSE /\ pc' = [pc EXCEPT ![c] = "done"]
               /\ order' = IF order = "approved" THEN "cancelled" ELSE order
               /\ Release(c)
               /\ UNCHANGED <<attempts, submits, pressedWhileStopped, pressedExpired>>
    /\ UNCHANGED <<stopped, expired>>

\* 申込のあと接続が切れ、ブラウザが同じ申込を自分で送り直す（注文係は押していない）。
Resend(c) ==
    /\ pc[c] = "waiting"
    /\ attempts[c] < MaxAttempts
    /\ attempts' = [attempts EXCEPT ![c] = @ + 1]
    /\ submits' = submits + 1
    /\ UNCHANGED <<order, stopped, expired, lock, pc, pressedWhileStopped, pressedExpired>>

\* 完了画面が見えた。
Complete(c) ==
    /\ pc[c] = "waiting"
    /\ order' = "placed"
    /\ pc' = [pc EXCEPT ![c] = "done"]
    /\ Release(c)
    /\ UNCHANGED <<stopped, expired, attempts, submits, pressedWhileStopped, pressedExpired>>

\* 完了画面が見えない（切断・待ち時間切れ・別の画面）: 結果不明。押し直さない。
GiveUp(c) ==
    /\ pc[c] = "waiting"
    /\ order' = "unknown"
    /\ pc' = [pc EXCEPT ![c] = "done"]
    /\ Release(c)
    /\ UNCHANGED <<stopped, expired, attempts, submits, pressedWhileStopped, pressedExpired>>

\* 本人の停止: 待たずにすぐ効く。承認済みは中止。
Stop ==
    /\ ~stopped
    /\ stopped' = TRUE
    /\ order' = IF order = "approved" THEN "cancelled" ELSE order
    /\ UNCHANGED <<expired, lock, pc, attempts, submits, pressedWhileStopped, pressedExpired>>

\* 時間がたって承認の期限が過ぎる。
Expire ==
    /\ ~expired
    /\ expired' = TRUE
    /\ UNCHANGED <<order, stopped, lock, pc, attempts, submits, pressedWhileStopped, pressedExpired>>

Next ==
    \/ \E c \in Callers : Begin(c) \/ Read(c) \/ Press(c) \/ Resend(c) \/ Complete(c) \/ GiveUp(c)
    \/ Stop
    \/ Expire

Spec == Init /\ [][Next]_vars

TypeOK ==
    /\ order \in {"approved", "committing", "placed", "unknown", "cancelled"}
    /\ stopped \in BOOLEAN /\ expired \in BOOLEAN
    /\ lock \in Callers \cup {None}
    /\ pc \in [Callers -> {"idle", "checked", "read", "waiting", "done"}]
    /\ attempts \in [Callers -> 0..MaxAttempts]
    /\ submits \in 0..(2 * MaxAttempts)

\* P1: 承認 1 つにつき、店に届く申込は高々 1 回（決まり 15・21、M9）。
AtMostOneSubmit == submits <= 1
\* P2: 停止のあとに押された申込はない（決まり 17・20）。
NoPressAfterStop == ~pressedWhileStopped
\* P3: 期限の切れた承認で押された申込はない（決まり 12・20）。
NoPressExpired == ~pressedExpired
\* S1（空回りの確認）: 「申込済みには届かない」とわざと主張する。全ての版で違反（= 届く）が期待値。
NeverPlaced == order /= "placed"
=============================================================================
