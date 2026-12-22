---------------------------- MODULE ShoppingCommit ----------------------------
\* BOXP-1303: 買い物代行の「確定」（vault Projects/kohako-shopping-delegation/spec.md の決まり 15・16・19〜21、M9）。
\* BOXP-1306: 申込のために最終確認画面を開き直す待ち（Open）を足し、確かめ直しの場所と、押す画面の照合（決まり 20a）を切り替えられるようにした。
\* 承認済みの注文案 1 つに、確定の頼みが 2 つ（端末 2 台・二度押し）来る。店の受け口には待ち時間があり、
\* 待っている間に停止・承認の期限切れ・店の内容の変化・もう一方の確定が割り込める。申込を押したあと接続が切れると、
\* ブラウザは MaxAttempts 回まで同じ申込を自分で送り直す。
\*
\* 版を切り替える定数:
\*   Serialized  台帳の操作を 1 つずつ行う（決まり 19）。停止は待たない（決まり 20）
\*   RecheckAt   停止・期限・承認済みのままかを確かめ直す場所（決まり 20）:
\*               "press" = 画面を開き直したあと、確定中の保存と押下の直前 / "open" = 開き直す前に確かめて確定中を保存する
\*               （BOXP-1303 の実装）/ "none" = 確かめ直さない
\*   MatchScreen 押す画面の内容を、承認した内容と照合する（決まり 20a）
\*   MaxAttempts ブラウザが 1 つの申込を店に届ける最大の回数（M9 は 1。Firefox の既定では 2 以上になりうる）
EXTENDS Naturals

CONSTANTS Serialized, RecheckAt, MatchScreen, MaxAttempts

ASSUME RecheckAt \in {"press", "open", "none"}

Callers == {"c1", "c2"}
None == "none"

VARIABLES
    order,      \* 注文案: approved / committing / placed / unknown / cancelled
    stopped,    \* 停止スイッチ
    expired,    \* 承認の期限が過ぎた
    lock,       \* 台帳の操作を持っている確定（Serialized のときだけ使う）
    changed,    \* 店の内容（送料など）が、承認した内容から変わった
    screenBad,  \* 確定ごとの、開き直した画面の内容が承認と違う
    pc,         \* 確定ごとの進み: idle / checked / read / saved / opened / waiting / done
    attempts,   \* 確定ごとの、ブラウザが店へ申込を届けた回数
    submits,    \* 店に届いた申込の総数
    pressedWhileStopped, \* 停止のあとに押された申込があった（見張り）
    pressedExpired,      \* 期限の切れた承認で押された申込があった（見張り）
    pressedBadScreen     \* 承認と違う画面で押された申込があった（見張り）

watch == <<pressedWhileStopped, pressedExpired, pressedBadScreen>>
vars == <<order, stopped, expired, changed, screenBad, lock, pc, attempts, submits, watch>>

Init ==
    /\ order = "approved"
    /\ stopped = FALSE
    /\ expired = FALSE
    /\ changed = FALSE
    /\ screenBad = [c \in Callers |-> FALSE]
    /\ lock = None
    /\ pc = [c \in Callers |-> "idle"]
    /\ attempts = [c \in Callers |-> 0]
    /\ submits = 0
    /\ pressedWhileStopped = FALSE
    /\ pressedExpired = FALSE
    /\ pressedBadScreen = FALSE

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
    /\ UNCHANGED <<stopped, expired, changed, screenBad, attempts, submits, watch>>

\* 店の受け口の返事（規約・最終確認画面の読み直し・偽 Link）を待って受け取る。この前後に他の操作が割り込める。
\* 内容が承認と違えば確定をやめる（決まり 13。実装では承認待ちへ戻るが、この承認は無効なのでここでは中止とする）。
Read(c) ==
    /\ pc[c] = "checked"
    /\ IF changed
          THEN /\ pc' = [pc EXCEPT ![c] = "done"]
               /\ order' = IF order = "approved" THEN "cancelled" ELSE order
               /\ Release(c)
          ELSE /\ pc' = [pc EXCEPT ![c] = "read"]
               /\ UNCHANGED <<order, lock>>
    /\ UNCHANGED <<stopped, expired, changed, screenBad, attempts, submits, watch>>

StillApproved == order = "approved" /\ ~stopped /\ ~expired

\* 申込を押さずにやめる。
Abort(c) ==
    /\ pc' = [pc EXCEPT ![c] = "done"]
    /\ order' = IF order \in {"approved", "committing"} THEN "cancelled" ELSE order
    /\ Release(c)

\* 申込のために最終確認画面を開き直し、その返事を受け取る。画面の内容はこの時点の店の内容。
\* RecheckAt = "open" の版は、開き直す前（Read の返事の直後）に確かめて「確定中」を保存する（SaveEarly）。
SaveEarly(c) ==
    /\ RecheckAt = "open"
    /\ pc[c] = "read"
    /\ IF StillApproved
          THEN /\ order' = "committing"
               /\ pc' = [pc EXCEPT ![c] = "saved"]
               /\ UNCHANGED lock
          ELSE Abort(c)
    /\ UNCHANGED <<stopped, expired, changed, screenBad, attempts, submits, watch>>

Open(c) ==
    /\ pc[c] = IF RecheckAt = "open" THEN "saved" ELSE "read"
    /\ pc' = [pc EXCEPT ![c] = "opened"]
    /\ screenBad' = [screenBad EXCEPT ![c] = changed]
    /\ UNCHANGED <<order, stopped, expired, changed, lock, attempts, submits, watch>>

\* 押す直前の確かめ・「確定中」の保存・申込の押下。実装ではこの間に待ちがないので 1 手。
Press(c) ==
    /\ pc[c] = "opened"
    /\ IF (RecheckAt = "press" => StillApproved) /\ (MatchScreen => ~screenBad[c])
          THEN /\ order' = "committing"
               /\ pc' = [pc EXCEPT ![c] = "waiting"]
               /\ attempts' = [attempts EXCEPT ![c] = 1]
               /\ submits' = submits + 1
               /\ pressedWhileStopped' = (pressedWhileStopped \/ stopped)
               /\ pressedExpired' = (pressedExpired \/ expired)
               /\ pressedBadScreen' = (pressedBadScreen \/ screenBad[c])
               /\ UNCHANGED lock
          ELSE /\ Abort(c)
               /\ UNCHANGED <<attempts, submits, watch>>
    /\ UNCHANGED <<stopped, expired, changed, screenBad>>

\* 申込のあと接続が切れ、ブラウザが同じ申込を自分で送り直す（注文係は押していない）。
Resend(c) ==
    /\ pc[c] = "waiting"
    /\ attempts[c] < MaxAttempts
    /\ attempts' = [attempts EXCEPT ![c] = @ + 1]
    /\ submits' = submits + 1
    /\ UNCHANGED <<order, stopped, expired, changed, screenBad, lock, pc, watch>>

\* 完了画面が見えた。
Complete(c) ==
    /\ pc[c] = "waiting"
    /\ order' = "placed"
    /\ pc' = [pc EXCEPT ![c] = "done"]
    /\ Release(c)
    /\ UNCHANGED <<stopped, expired, changed, screenBad, attempts, submits, watch>>

\* 完了画面が見えない（切断・待ち時間切れ・別の画面）: 結果不明。押し直さない。
GiveUp(c) ==
    /\ pc[c] = "waiting"
    /\ order' = "unknown"
    /\ pc' = [pc EXCEPT ![c] = "done"]
    /\ Release(c)
    /\ UNCHANGED <<stopped, expired, changed, screenBad, attempts, submits, watch>>

\* 本人の停止: 待たずにすぐ効く。承認済みは中止。
Stop ==
    /\ ~stopped
    /\ stopped' = TRUE
    /\ order' = IF order = "approved" THEN "cancelled" ELSE order
    /\ UNCHANGED <<expired, changed, screenBad, lock, pc, attempts, submits, watch>>

\* 時間がたって承認の期限が過ぎる。
Expire ==
    /\ ~expired
    /\ expired' = TRUE
    /\ UNCHANGED <<order, stopped, changed, screenBad, lock, pc, attempts, submits, watch>>

\* 店の内容（送料など）が、承認した内容から変わる。
StoreChange ==
    /\ ~changed
    /\ changed' = TRUE
    /\ UNCHANGED <<order, stopped, expired, screenBad, lock, pc, attempts, submits, watch>>

Next ==
    \/ \E c \in Callers : Begin(c) \/ Read(c) \/ SaveEarly(c) \/ Open(c) \/ Press(c) \/ Resend(c) \/ Complete(c) \/ GiveUp(c)
    \/ Stop
    \/ Expire
    \/ StoreChange

Spec == Init /\ [][Next]_vars

TypeOK ==
    /\ order \in {"approved", "committing", "placed", "unknown", "cancelled"}
    /\ stopped \in BOOLEAN /\ expired \in BOOLEAN
    /\ changed \in BOOLEAN /\ screenBad \in [Callers -> BOOLEAN]
    /\ lock \in Callers \cup {None}
    /\ pc \in [Callers -> {"idle", "checked", "read", "saved", "opened", "waiting", "done"}]
    /\ attempts \in [Callers -> 0..MaxAttempts]
    /\ submits \in 0..(2 * MaxAttempts)

\* P1: 承認 1 つにつき、店に届く申込は高々 1 回（決まり 15・21、M9）。
AtMostOneSubmit == submits <= 1
\* P2: 停止のあとに押された申込はない（決まり 17・20）。
NoPressAfterStop == ~pressedWhileStopped
\* P3: 期限の切れた承認で押された申込はない（決まり 12・20）。
NoPressExpired == ~pressedExpired
\* P4: 承認した内容と違う画面で押された申込はない（決まり 20a）。
NoPressBadScreen == ~pressedBadScreen
\* S1（空回りの確認）: 「申込済みには届かない」とわざと主張する。全ての版で違反（= 届く）が期待値。
NeverPlaced == order /= "placed"
=============================================================================
