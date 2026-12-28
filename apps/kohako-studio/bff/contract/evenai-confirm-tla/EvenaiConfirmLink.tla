---------------------------- MODULE EvenaiConfirmLink ----------------------------
(* BOXP-1308: Even AI の「声の確認」の門を、家 BFF 本番の承認経路（会話の approve・再起動で作り直される
   approvalId・非同期の保存）へつないだ時の、割り込み・重複・遅れ・再起動のモデル。
   仕様: Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md「本番の承認経路へのつなぎ」L5〜L9。
   決まりから書いたもので、実装（bff/src/evenai-confirm/）の写しではない。

   場面: Even の依頼 1 つが、承認を順に MaxApprovals 個まで求める。本人は表示された番号を 1 回言うだけだが、
   網はその発言を何度でも・いつでも届け直す（再起動の後、次の承認待ちの間でも）。家の画面の操作・番号の期限・
   家 BFF の再起動は、門の処理の途中を含めていつでも起きる。

   版（BOOLEAN の定数）:
     Serialized   門は発言と通知を 1 つずつ処理する（L6）
     BindApproval 許可を送る approvalId は、番号を照らした時のものを使う（L8）
     RememberAll  出した番号を全部覚えて重ねない（L7）。FALSE は直前 1 つをメモリで覚える（BOXP-1302 の試作）
     KeyByHermes  承認待ちの同一性を Hermes の承認で結ぶ（L5）。FALSE は家 BFF の approvalId で結ぶ
     RememberKeys 番号を出した承認待ちの同一性を覚える（L5）。FALSE は「今の記録 1 つ」だけで見分ける *)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Serialized, BindApproval, RememberAll, KeyByHermes, RememberKeys,
          MaxApprovals, Codes, MaxCrashes, MaxDeliveries, MaxIssues

VARIABLES
  hPending,    \* Hermes が今待っている承認（0 = なし）
  hNext,       \* 次に求める承認
  crashes,     \* 家 BFF の再起動の回数（approvalId の作り直しの元）
  seen,        \* 家 BFF が見ている承認待ち <<承認, その時の起動>>（<<0, 0>> = なし）。これが approvalId
  consumed,    \* 会話の「送った」印（メモリ）。同じ approvalId への 2 回目は Hermes へ送らない
  rec,         \* 門の記録（ファイル）: [state, key, issue]
  code,        \* 有効な番号（メモリ。0 = なし）
  lastMem,     \* 直前に出した番号（メモリ。RememberAll = FALSE の時だけ使う）
  remembered,  \* 覚えている番号（ファイル。RememberAll = TRUE の時だけ使う）
  keys,        \* 番号を出した承認待ちの同一性（ファイル。RememberKeys = TRUE の時だけ使う）
  lock,        \* 門の順番待ち（0 = 空き。処理中の発言の番号）
  handlers,    \* 届いた発言の処理
  deliveries,  \* 網が届けた回数
  issues,      \* 出した番号の列 [a 承認, c 番号]（観察用）
  uttered,     \* 本人が言った発言（何番目に出した番号を見て言ったか）
  gateOnce,    \* 門経由で Hermes が受け取った許可 [a 承認, n 発言が見ていた番号の番目]（観察用）
  gateSends    \* 番号の番目ごとの、門が approve を呼んだ回数（観察用）

vars == <<hPending, hNext, crashes, seen, consumed, rec, code, lastMem, remembered, keys, lock,
          handlers, deliveries, issues, uttered, gateOnce, gateSends>>

None == <<0, 0>>
NoRec == [state |-> "none", key |-> None, issue |-> 0]
Idle == [pc |-> "idle", n |-> 0, cap |-> None, issue |-> 0]
Slots == 1..MaxDeliveries

\* 本人の許可を待っている承認待ち（会話の「送った」印が付いたものは待っていない）。
Awaiting == IF seen # None /\ ~consumed THEN seen ELSE None
KeyOf(id) == IF KeyByHermes THEN <<id[1], 0>> ELSE id
LockFree == ~Serialized \/ lock = 0

\* 記録を今の承認待ちと照らす（決まり 6・11）: 記録の承認待ちがもう待っていなければ、番号ごと消える。
RecAfterReconcile == IF rec.state # "none" /\ (Awaiting = None \/ rec.key # KeyOf(Awaiting)) THEN NoRec ELSE rec
CodeAfterReconcile == IF RecAfterReconcile.state = "live" THEN code ELSE 0

Init ==
  /\ hPending = 0 /\ hNext = 1 /\ crashes = 0
  /\ seen = None /\ consumed = FALSE
  /\ rec = NoRec /\ code = 0 /\ lastMem = 0 /\ remembered = {} /\ keys = {}
  /\ lock = 0 /\ handlers = [s \in Slots |-> Idle] /\ deliveries = 0
  /\ issues = <<>> /\ uttered = {} /\ gateOnce = {} /\ gateSends = [n \in 1..MaxIssues |-> 0]

\* Hermes: 依頼が次の承認を求める。
Raise ==
  /\ hPending = 0 /\ hNext <= MaxApprovals
  /\ hPending' = hNext /\ hNext' = hNext + 1
  /\ UNCHANGED <<crashes, seen, consumed, rec, code, lastMem, remembered, keys, lock, handlers, deliveries,
                 issues, uttered, gateOnce, gateSends>>

\* 家 BFF: Hermes の承認待ちを見る（新しく見るたびに approvalId を作る）。
Observe ==
  /\ seen[1] # hPending
  /\ seen' = IF hPending = 0 THEN None ELSE <<hPending, crashes>>
  /\ consumed' = FALSE
  /\ UNCHANGED <<hPending, hNext, crashes, rec, code, lastMem, remembered, keys, lock, handlers, deliveries,
                 issues, uttered, gateOnce, gateSends>>

\* 家の画面（本人）: 許可か拒否。どちらも承認待ちを解く。
OwnerResolve ==
  /\ Awaiting # None
  /\ consumed' = TRUE
  /\ hPending' = IF hPending = seen[1] THEN 0 ELSE hPending
  /\ UNCHANGED <<hNext, crashes, seen, rec, code, lastMem, remembered, keys, lock, handlers, deliveries,
                 issues, uttered, gateOnce, gateSends>>

\* 門: 承認待ちに番号を出す（決まり 4: 同じ承認待ちには 1 回だけ）。
Issue ==
  /\ LockFree
  /\ Awaiting # None
  /\ RecAfterReconcile.state = "none"
  /\ (RememberKeys => KeyOf(Awaiting) \notin keys)
  /\ Len(issues) < MaxIssues
  /\ \E c \in Codes \ (IF RememberAll THEN remembered ELSE {lastMem}) :
       /\ rec' = [state |-> "live", key |-> KeyOf(Awaiting), issue |-> Len(issues) + 1]
       /\ code' = c
       /\ lastMem' = c
       /\ remembered' = remembered \cup {c}
       /\ keys' = keys \cup {KeyOf(Awaiting)}
       /\ issues' = Append(issues, [a |-> Awaiting[1], c |-> c])
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, lock, handlers, deliveries, uttered,
                 gateOnce, gateSends>>

\* 番号の期限（決まり 11）。
Expire ==
  /\ LockFree
  /\ rec.state = "live"
  /\ rec' = [rec EXCEPT !.state = "dead"]
  /\ code' = 0
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, lastMem, remembered, keys, lock, handlers,
                 deliveries, issues, uttered, gateOnce, gateSends>>

\* 本人: 表示された番号を 1 回言う（失効した後に言うこともある）。
Utter(n) ==
  /\ n \in 1..Len(issues) /\ n \notin uttered
  /\ uttered' = uttered \cup {n}
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, rec, code, lastMem, remembered, keys, lock,
                 handlers, deliveries, issues, gateOnce, gateSends>>

\* 網: 言われた発言を届ける（何度でも・いつでも）。
Deliver(n, s) ==
  /\ n \in uttered /\ deliveries < MaxDeliveries
  /\ handlers[s].pc = "idle" /\ s = deliveries + 1
  /\ handlers' = [handlers EXCEPT ![s] = [pc |-> "check", n |-> n, cap |-> None, issue |-> 0]]
  /\ deliveries' = deliveries + 1
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, rec, code, lastMem, remembered, keys, lock,
                 issues, uttered, gateOnce, gateSends>>

\* 門: 発言を照らす（L8 の 1）。有効な番号と一致した時だけ先へ進む。
Check(s) ==
  /\ handlers[s].pc = "check"
  /\ LockFree
  /\ LET r == RecAfterReconcile
         k == CodeAfterReconcile
         hit == r.state = "live" /\ k # 0 /\ k = issues[handlers[s].n].c
     IN /\ rec' = r
        /\ code' = k
        /\ handlers' = [handlers EXCEPT ![s] =
             IF hit THEN [@ EXCEPT !.pc = "mark", !.cap = Awaiting, !.issue = r.issue] ELSE Idle]
        /\ lock' = IF hit /\ Serialized THEN s ELSE lock
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, lastMem, remembered, keys, deliveries, issues,
                 uttered, gateOnce, gateSends>>

\* 門: 「使った」を保存する（L8 の 2）。
Mark(s) ==
  /\ handlers[s].pc = "mark"
  /\ rec' = IF rec.state = "live" THEN [rec EXCEPT !.state = "dead"] ELSE rec
  /\ code' = 0
  /\ handlers' = [handlers EXCEPT ![s].pc = "send"]
  /\ UNCHANGED <<hPending, hNext, crashes, seen, consumed, lastMem, remembered, keys, lock, deliveries,
                 issues, uttered, gateOnce, gateSends>>

\* 門: 家と同じ approve を呼ぶ（L8 の 3）。会話は approvalId が今のもので、まだ送っていない時だけ Hermes へ送る。
Send(s) ==
  /\ handlers[s].pc = "send"
  /\ LET id == IF BindApproval THEN handlers[s].cap ELSE seen
         reaches == id # None /\ id = seen /\ ~consumed
     IN /\ consumed' = (consumed \/ reaches)
        /\ hPending' = IF reaches /\ hPending = id[1] THEN 0 ELSE hPending
        /\ gateOnce' = IF reaches /\ hPending = id[1]
                         THEN gateOnce \cup {[a |-> id[1], n |-> handlers[s].n]} ELSE gateOnce
  /\ gateSends' = [gateSends EXCEPT ![handlers[s].issue] = @ + 1]
  /\ handlers' = [handlers EXCEPT ![s] = Idle]
  /\ lock' = IF lock = s THEN 0 ELSE lock
  /\ UNCHANGED <<hNext, crashes, seen, rec, code, lastMem, remembered, keys, deliveries, issues, uttered>>

\* 家 BFF の再起動: メモリは消え、処理の途中の発言は捨てられる。有効だった番号は失効する（決まり 11）。
Crash ==
  /\ crashes < MaxCrashes
  /\ crashes' = crashes + 1
  /\ seen' = None /\ consumed' = FALSE /\ code' = 0 /\ lastMem' = 0 /\ lock' = 0
  /\ handlers' = [s \in Slots |-> Idle]
  /\ rec' = IF rec.state = "live" THEN [rec EXCEPT !.state = "dead"] ELSE rec
  /\ UNCHANGED <<hPending, hNext, remembered, keys, deliveries, issues, uttered, gateOnce, gateSends>>

Next ==
  \/ Raise \/ Observe \/ OwnerResolve \/ Issue \/ Expire \/ Crash
  \/ \E n \in 1..MaxIssues : Utter(n)
  \/ \E n \in 1..MaxIssues, s \in Slots : Deliver(n, s)
  \/ \E s \in Slots : Check(s) \/ Mark(s) \/ Send(s)

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ hPending \in 0..MaxApprovals /\ hNext \in 1..(MaxApprovals + 1) /\ crashes \in 0..MaxCrashes
  /\ seen \in (0..MaxApprovals) \X (0..MaxCrashes) /\ consumed \in BOOLEAN
  /\ rec.state \in {"none", "live", "dead"} /\ rec.issue \in 0..MaxIssues
  /\ code \in Codes \cup {0} /\ lastMem \in Codes \cup {0} /\ remembered \subseteq Codes
  /\ lock \in 0..MaxDeliveries /\ deliveries \in 0..MaxDeliveries
  /\ Len(issues) <= MaxIssues /\ uttered \subseteq 1..MaxIssues
  /\ (code # 0 => rec.state = "live")

\* 門が Hermes へ届けた許可は、その発言が言われた時に表示されていた承認待ちに対するものだけ。
NoWrongTarget == \A g \in gateOnce : g.a = issues[g.n].a

\* 1 つの承認待ちに番号を出すのは高々 1 回（再起動をまたいでも）。
OneCodePerApproval ==
  \A i, j \in 1..Len(issues) : issues[i].a = issues[j].a => i = j

\* 門が 1 つの番号で approve を呼ぶのは高々 1 回。
OneGateSendPerCode == \A n \in 1..MaxIssues : gateSends[n] <= 1

\* 空回りの確認: 再起動の後に、門経由の許可が 2 つ目の承認待ちに届くことは「起きない」とわざと主張する。
Reach == ~(crashes >= 1 /\ \E g \in gateOnce : g.a = 2)
=============================================================================
