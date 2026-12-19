---------------------------- MODULE EvenaiParity ----------------------------
(***************************************************************************)
(* BOXP-1309: Even AI から番号なしで「承認」した時の対象の照合（差B）。         *)
(* 仕様: vault Projects/kohako-even-g2/custom-agent-spec.md                   *)
(*       「家と同じ権限（BOXP-1309）」決まり 5。                               *)
(*                                                                         *)
(* 登場するもの                                                             *)
(*   - 家 BFF の承認待ち pending（0 = 無し。id は 1..MaxId で使い回さない）。   *)
(*   - adapter の shown（最後に書き終えた承認待ち）と readable（書き終えて     *)
(*     3 秒たった）、epoch（受けた発言の数）。                                  *)
(*   - 書いている途中の応答 resps（同時に 2 つまで）。                          *)
(*   - 届く前の発言 inq（本人の発言と Even App の送り直し）。                   *)
(*   - 影の変数: lastSeen（本人が最後に目にした承認待ち）、grants（Even から   *)
(*     の承認の記録。どの発言＝本人がどの承認待ちのつもりで言ったか付き）。     *)
(*                                                                         *)
(* Even App の前提（未確認・実機で確かめる）: 本人の次の発言は、前の発言の      *)
(* 応答を受け取るか諦めた後にだけ送る。送り直しはその発言の応答待ちとして扱う  *)
(* （同時に応答を待つ発言は送り直しを含めて 1 つ）。                             *)
(* 時間の前提（模型に入れたもの）: 書き終えた直後に Even App が待ちきれずに     *)
(* 送り直す発言は、3 秒たつ前に adapter に届く（Readable はそれが残る間は       *)
(* 起きない）。それ以外の到着の時刻は自由。                                     *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Variant,   \* "impl" | "show-at-start" | "no-consume" | "no-read-guard"
          MaxId,     \* 承認待ちの数
          MaxSay,    \* 本人の発言の数
          MaxResend  \* Even App の送り直しの数

VARIABLES pending, nextId, shown, readable, epoch, resps, inq, lastSeen,
          grants, said, resent, uses, waiting

vars == <<pending, nextId, shown, readable, epoch, resps, inq, lastSeen,
          grants, said, resent, uses, waiting>>

Ids == 1..MaxId
Utter == [basis : 0..MaxId, fast : BOOLEAN, seq : 1..MaxSay]
Resp == [kind : {"show", "plain"}, a : 0..MaxId, basis : 0..MaxId, ep : Nat, seq : 0..MaxSay]

TypeOK ==
  /\ pending \in 0..MaxId /\ nextId \in 1..(MaxId + 1)
  /\ shown \in 0..MaxId /\ readable \in BOOLEAN /\ epoch \in Nat
  /\ resps \subseteq Resp /\ Cardinality(resps) <= 2
  /\ inq \in Seq(Utter) /\ lastSeen \in 0..MaxId
  /\ grants \subseteq [id : Ids, basis : 0..MaxId]

Init ==
  /\ pending = 0 /\ nextId = 1 /\ shown = 0 /\ readable = FALSE /\ epoch = 0
  /\ resps = {} /\ inq = <<>> /\ lastSeen = 0 /\ grants = {}
  /\ said = 0 /\ resent = 0
  /\ waiting = 0  \* Even App が応答を待っている本人の発言の番号（0 = 無し。送り直しは元の発言の番号）
  /\ uses = [i \in Ids |-> 0]   \* 承認待ちごとに adapter が POST approvals を送った回数

\* 家 BFF に新しい承認待ちが立つ（Hermes が道具の承認を求める）。
NewApproval ==
  /\ pending = 0 /\ nextId <= MaxId
  /\ pending' = nextId /\ nextId' = nextId + 1
  /\ UNCHANGED <<shown, readable, epoch, resps, inq, lastSeen, grants, said, resent, uses, waiting>>

\* 家の画面で先に許可・拒否する、または 280 秒で自動拒否。
HomeOrExpire ==
  /\ pending # 0 /\ pending' = 0
  /\ UNCHANGED <<nextId, shown, readable, epoch, resps, inq, lastSeen, grants, said, resent, uses, waiting>>

\* 本人が「承認」と言う。つもりの対象は本人が最後に目にした承認待ち（無ければ 0）。
UserSays ==
  /\ said < MaxSay /\ Len(inq) < 2 /\ waiting = 0
  /\ inq' = Append(inq, [basis |-> lastSeen, fast |-> FALSE, seq |-> said + 1])
  /\ said' = said + 1 /\ waiting' = said + 1
  /\ UNCHANGED <<pending, nextId, shown, readable, epoch, resps, lastSeen, grants, resent, uses>>

\* adapter が発言を受けた時に shown を取り出す（決まり 5）。
Take(readNow) ==
  IF Variant = "no-read-guard" THEN shown ELSE IF readNow THEN shown ELSE 0

ClearOnTake(s) == IF Variant = "no-consume" THEN s ELSE 0
ClearReadable == IF Variant = "no-consume" THEN readable ELSE FALSE

\* 書き始め（show-at-start の版は書き始めで shown を置く）。
StartShow(a, u, ep) ==
  /\ resps' = resps \cup {[kind |-> "show", a |-> a, basis |-> u.basis, ep |-> ep, seq |-> u.seq]}

\* adapter が届いた発言を 1 つ処理する。
\*   取り出した値 t があり家の承認待ちと一致 → 承認（POST approvals が 200）。
\*     その後の応答は普通の文か、続けて立った次の承認待ちの表示。
\*   t があるが一致しない → 家 BFF が 409。普通の文で答える。
\*   t が無い → 承認待ちがあれば出し直し、無ければ普通の発言。
Process ==
  /\ inq # <<>> /\ Cardinality(resps) < 2
  /\ LET u == Head(inq)
         t == Take(readable)
         ep == epoch + 1
     IN /\ inq' = Tail(inq)
        /\ epoch' = ep
        /\ uses' = IF t # 0 THEN [uses EXCEPT ![t] = @ + 1] ELSE uses
        /\ \/ /\ t # 0 /\ pending = t
              /\ grants' = grants \cup {[id |-> t, basis |-> u.basis]}
              /\ \/ /\ pending' = 0 /\ nextId' = nextId
                    /\ resps' = resps \cup {[kind |-> "plain", a |-> 0, basis |-> u.basis, ep |-> ep, seq |-> u.seq]}
                    /\ shown' = ClearOnTake(shown) /\ readable' = ClearReadable
                 \/ /\ nextId <= MaxId
                    /\ pending' = nextId /\ nextId' = nextId + 1
                    /\ StartShow(nextId, u, ep)
                    /\ IF Variant = "show-at-start"
                         THEN shown' = nextId /\ readable' = TRUE
                         ELSE shown' = ClearOnTake(shown) /\ readable' = ClearReadable
           \/ /\ t # 0 /\ pending # t
              /\ resps' = resps \cup {[kind |-> "plain", a |-> 0, basis |-> u.basis, ep |-> ep, seq |-> u.seq]}
              /\ shown' = ClearOnTake(shown) /\ readable' = ClearReadable
              /\ UNCHANGED <<pending, nextId, grants>>
           \/ /\ t = 0 /\ pending # 0
              /\ StartShow(pending, u, ep)
              /\ IF Variant = "show-at-start"
                   THEN shown' = pending /\ readable' = TRUE
                   ELSE shown' = ClearOnTake(shown) /\ readable' = ClearReadable
              /\ UNCHANGED <<pending, nextId, grants>>
           \/ /\ t = 0 /\ pending = 0
              /\ resps' = resps \cup {[kind |-> "plain", a |-> 0, basis |-> u.basis, ep |-> ep, seq |-> u.seq]}
              /\ shown' = ClearOnTake(shown) /\ readable' = ClearReadable
              /\ UNCHANGED <<pending, nextId, grants>>
  /\ UNCHANGED <<lastSeen, said, resent, waiting>>

\* 書き終えた時に shown を置くのは、その後に別の発言を受けていない時だけ。
AfterFinish(r) ==
  IF Variant = "show-at-start" THEN UNCHANGED <<shown, readable>>
  ELSE IF r.ep = epoch
         THEN shown' = (IF r.kind = "show" THEN r.a ELSE 0) /\ readable' = FALSE
         ELSE UNCHANGED <<shown, readable>>

\* 応答を書き終え、本人がそれを目にする。
Finish ==
  \E r \in resps :
    /\ resps' = resps \ {r}
    /\ lastSeen' = (IF r.kind = "show" THEN r.a ELSE 0)
    /\ AfterFinish(r)
    /\ waiting' = IF r.seq = waiting THEN 0 ELSE waiting
    /\ UNCHANGED <<pending, nextId, epoch, inq, grants, said, resent, uses>>

\* 書き終えたが Even App はもう待ちきれずに切っていた（本人は見ていない）。
\* Even App はすぐ同じ発言を送り直す（3 秒たつ前に届く）。送り直しの応答を待つ間、本人の次の発言は送らない。
FinishLate ==
  \E r \in resps :
    /\ resent < MaxResend /\ Len(inq) < 2 /\ r.seq = waiting
    /\ resps' = resps \ {r}
    /\ inq' = Append(inq, [basis |-> r.basis, fast |-> TRUE, seq |-> r.seq])
    /\ resent' = resent + 1
    /\ AfterFinish(r)
    /\ UNCHANGED waiting
    /\ UNCHANGED <<pending, nextId, epoch, lastSeen, grants, said, uses>>

\* 書いている途中で切れた（本人は見ていない）。Even App が後で送り直すこともある。
Abort ==
  \E r \in resps :
    /\ resps' = resps \ {r}
    /\ \/ /\ UNCHANGED <<inq, resent>>
          /\ waiting' = IF r.seq = waiting THEN 0 ELSE waiting
       \/ /\ resent < MaxResend /\ Len(inq) < 2 /\ r.seq = waiting
          /\ inq' = Append(inq, [basis |-> r.basis, fast |-> FALSE, seq |-> r.seq])
          /\ resent' = resent + 1
          /\ UNCHANGED waiting
    /\ UNCHANGED <<pending, nextId, shown, readable, epoch, lastSeen, grants, said, uses>>

\* 書き終えてから 3 秒たつ（すぐの送り直しが残っている間は起きない＝時間の前提）。
Readable ==
  /\ shown # 0 /\ ~readable
  /\ \A i \in 1..Len(inq) : ~inq[i].fast
  /\ readable' = TRUE
  /\ UNCHANGED <<pending, nextId, shown, epoch, resps, inq, lastSeen, grants, said, resent, uses, waiting>>

Next == NewApproval \/ HomeOrExpire \/ UserSays \/ Process \/ Finish \/ FinishLate \/ Abort \/ Readable

Spec == Init /\ [][Next]_vars

(* 性質 *)
\* Even からの承認は、本人がその承認待ちを目にした後に、それを指して言った発言でだけ起きる。
OnlySeenTarget == \A g \in grants : g.id = g.basis
\* 1 つの承認待ちへ adapter が POST approvals を送るのは 1 回まで（家 BFF の使い切りに頼らない adapter 側の性質）。
OneUsePerShow == \A i \in Ids : uses[i] <= 1
=============================================================================
