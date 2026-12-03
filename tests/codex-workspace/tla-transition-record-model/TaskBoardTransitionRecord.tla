---------------------------- MODULE TaskBoardTransitionRecord ----------------------------
(* BOXP-950: 遷移記録の一本化（Projects/task-board-assignment-integrity/spec.md の
   「遷移記録の一本化」節 T1〜T8）を、票 1 枚・runner 1 台で調べる。
   ../tla-handoff-model/ は票とカードを 1 つにまとめていたため、「記録・カード・票の書込みの間の
   停止」と「その間の本人の操作」の組（codex review 12〜16 回目の指摘）を表せなかった。
   ここでは遷移記録 rec（開始記録 run・成立した行き先 apply・連鎖 chain と成立時の承認数 seen）、
   カード card、票 ticket を別々の変数にし、runner の書込みを 1 つずつの手にして、
   その間の停止（Halt）・次の lock の再開時確認（Resume）・本人の操作の全順序を調べる。
   H1〜H8 のうち H4 の「引き継ぎ不可」と H5（連鎖の上限）だけを入れる（他は表のテストが受け持つ）。
   Variant: "spec" = T1〜T8 /
     "old-drop"      = 成立後に本人の新しい rev が来たら計画と連鎖の項目を捨てて判定し直す（arch#16000、(d)）/
     "old-recheck"   = 書く直前に Conditions を読み直し、引き継ぎ不可なら Blocked に替える（arch#16000、(m)）/
     "old-doneclear" = Done の連鎖の消去を開始記録の削除の前の別の書込みにし、再開時は Done を計画と見ない（arch#16000）/
     "old-project"   = run の lock が無ければ、開始記録が残っていても票の担当をカードへ写す（arch#16000）。 *)
EXTENDS Naturals, Sequences

CONSTANTS Agents, Variant, MaxSteps, Limit

Owner == "boxp"
Lanes == {"ready", "blocked", "done"}
Asg == Agents \cup {Owner}
NoRun == [agent |-> Owner, srev |-> 0]
NoApply == [kind |-> "none", lane |-> "ready", asg |-> Owner, rev |-> 0]

VARIABLES
  card,     \* カード: [lane, asg, rev]
  ticket,   \* 票: [lane, asg, rev]
  rec,      \* 遷移記録: [run, apply, chain, seen]
  forbid,   \* Conditions の「引き継ぎ不可」
  appr,     \* Conditions の【承認】引き継ぎ先 の数（0..1）
  pc,       \* runner: "idle" | "running" | "committed" | "card" | "ticket" | "cleared"
  alive,    \* 担当の process が生きている（run 中、または runner の停止で取り残された）
  nextRev, steps,
  gLegit,   \* ghost: 本人か runner の成立した遷移が最後に決めた担当
  gChain,   \* ghost: 本人の最後の担当指示の後に成立した移譲の数
  gLast,    \* ghost: 最後に成立した移譲の先
  gDone,    \* ghost: Done が成立した後、まだ誰も着手していない
  bad,      \* ghost: 本人も runner も決めていない担当が着手した
  stale     \* ghost: Done の後の最初の着手で連鎖が空でなかった

vars == <<card, ticket, rec, forbid, appr, pc, alive, nextRev, steps, gLegit, gChain, gLast, gDone, bad, stale>>

Cell == [lane : Lanes, asg : Asg, rev : 0..(MaxSteps + 1)]

TypeOK ==
  /\ card \in Cell /\ ticket \in Cell
  /\ rec.chain \in Seq(Agents) /\ rec.seen \in 0..1
  /\ forbid \in BOOLEAN /\ appr \in 0..1
  /\ pc \in {"idle", "running", "committed", "card", "ticket", "cleared"}
  /\ alive \in BOOLEAN /\ steps \in 0..MaxSteps
  /\ gLegit \in Asg /\ gChain \in Nat /\ bad \in BOOLEAN /\ stale \in BOOLEAN

Last(s) == s[Len(s)]
Front(s) == SubSeq(s, 1, Len(s) - 1)

Init ==
  \E c \in {<<>>, <<"a">>} :
    /\ card = [lane |-> "ready", asg |-> "a", rev |-> 0]
    /\ ticket = card
    /\ rec = [run |-> NoRun, apply |-> NoApply, chain |-> c, seen |-> 0]
    /\ forbid = FALSE /\ appr = 0
    /\ pc = "idle" /\ alive = FALSE
    /\ nextRev = 1 /\ steps = 0
    /\ gLegit = "a" /\ gChain = Len(c) /\ gLast = IF c = <<>> THEN Owner ELSE "a"
    /\ gDone = FALSE /\ bad = FALSE /\ stale = FALSE

Step == steps < MaxSteps /\ steps' = steps + 1

Target(ap) == [lane |-> ap.lane, asg |-> ap.asg, rev |-> ap.rev]

(* T5: 着手時、開始記録と同じ 1 回の書込みで連鎖を数え直す。 *)
Start ==
  /\ pc = "idle" /\ rec.run = NoRun /\ rec.apply = NoApply
  /\ card.lane = "ready" /\ ticket.lane = "ready"
  /\ card.rev = ticket.rev /\ card.asg = ticket.asg /\ card.asg \in Agents
  /\ LET a == card.asg
         restart == (Len(rec.chain) > 0 /\ Last(rec.chain) # a) \/ appr > rec.seen
         chain2 == IF restart THEN <<>> ELSE rec.chain
     IN /\ rec' = [rec EXCEPT !.run = [agent |-> a, srev |-> card.rev], !.chain = chain2,
                               !.seen = IF restart THEN appr ELSE @]
        /\ bad' = (bad \/ a # gLegit)
        /\ stale' = (stale \/ (gDone /\ chain2 # <<>>))
  /\ gDone' = FALSE
  /\ pc' = "running" /\ alive' = TRUE
  /\ UNCHANGED <<card, ticket, forbid, appr, nextRev, gLegit, gChain, gLast>>

(* T2: 成立は遷移記録への 1 回の書込み。 *)
Commit(kind, lane, asg) ==
  /\ rec' = [rec EXCEPT !.apply = [kind |-> kind, lane |-> lane, asg |-> asg, rev |-> nextRev],
                        !.chain = IF kind = "handoff" THEN Append(@, asg) ELSE @,
                        !.seen = IF kind = "handoff" THEN appr ELSE @]
  /\ nextRev' = nextRev + 1
  /\ pc' = "committed"
  /\ gLegit' = IF kind = "done" THEN gLegit ELSE asg
  /\ gChain' = CASE kind = "handoff" -> gChain + 1 [] kind = "done" -> 0 [] OTHER -> gChain
  /\ gLast' = IF kind = "handoff" THEN asg ELSE gLast
  /\ gDone' = (kind = "done")

ClearRun == rec' = [rec EXCEPT !.run = NoRun] /\ pc' = "idle"
            /\ UNCHANGED <<nextRev, gLegit, gChain, gLast, gDone>>

End ==
  /\ pc = "running" /\ alive' = FALSE
  /\ LET a == rec.run.agent
         s == rec.run.srev
         external == card.rev # s \/ ticket.rev # s
     IN IF external
        THEN IF card.asg = ticket.asg THEN ClearRun ELSE Commit("blocked", "blocked", Owner)
        ELSE IF ticket.asg # a
        THEN Commit("blocked", "blocked", Owner)  \* rev の無い担当変更（表 4）
        ELSE \/ \E t \in Agents \ {a} :
                  IF ~forbid /\ Len(rec.chain) < Limit
                  THEN Commit("handoff", "ready", t)
                  ELSE Commit("blocked", "blocked", Owner)
             \/ Commit("done", "done", a)
             \/ ClearRun  \* 通常の継続
  /\ UNCHANGED <<card, ticket, forbid, appr, bad, stale>>

Current(c, ap) == c.rev \in {rec.run.srev, ap.rev}

(* T3: 成立後の書込みは :apply の写し。本人の新しい rev がある側は書かない。 *)
WriteCard ==
  /\ pc = "committed"
  /\ IF Variant = "old-recheck" /\ forbid /\ rec.apply.kind = "handoff" /\ Current(card, rec.apply) /\ Current(ticket, rec.apply)
     THEN /\ rec' = [rec EXCEPT !.apply = [kind |-> "blocked", lane |-> "blocked", asg |-> Owner, rev |-> nextRev],
                                !.chain = Front(@)]
          /\ nextRev' = nextRev + 1 /\ gLegit' = Owner
          /\ UNCHANGED <<card, pc>>
     ELSE /\ card' = IF Current(card, rec.apply) THEN Target(rec.apply) ELSE card
          /\ pc' = IF Current(card, rec.apply) THEN "card" ELSE "idle"  \* 実装は書かずに例外 → 記録を残して次の lock へ
          /\ UNCHANGED <<rec, nextRev, gLegit>>
  /\ UNCHANGED <<ticket, forbid, appr, alive, gChain, gLast, gDone, bad, stale>>

WriteTicket ==
  /\ pc = "card"
  /\ ticket' = IF Current(ticket, rec.apply) THEN Target(rec.apply) ELSE ticket
  /\ pc' = IF Current(ticket, rec.apply) THEN "ticket" ELSE "idle"
  /\ UNCHANGED <<card, rec, forbid, appr, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

Finished(ap) == [run |-> NoRun, apply |-> NoApply,
                 chain |-> IF ap.kind = "done" THEN <<>> ELSE rec.chain, seen |-> rec.seen]

(* T6: Done は終わりの 1 回の書込みで連鎖も消す。old-doneclear は別の書込み（その間で止まり得る）。 *)
Finish ==
  /\ \/ /\ pc = "ticket"
        /\ IF Variant = "old-doneclear" /\ rec.apply.kind = "done"
           THEN rec' = [rec EXCEPT !.chain = <<>>] /\ pc' = "cleared"
           ELSE rec' = Finished(rec.apply) /\ pc' = "idle"
     \/ /\ pc = "cleared"
        /\ rec' = [rec EXCEPT !.run = NoRun, !.apply = NoApply] /\ pc' = "idle"
  /\ UNCHANGED <<card, ticket, forbid, appr, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

Halt ==
  /\ pc \in {"running", "committed", "card", "ticket", "cleared"}
  /\ pc' = "idle"
  /\ UNCHANGED <<card, ticket, rec, forbid, appr, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

(* 再開時確認（記録が無い成立前の停止）: 表 1〜4。HANDOFF は再開時には成立しない。 *)
JudgeNoApply(r) ==
  LET a == r.run.agent
      s == r.run.srev
      external == card.rev # s \/ ticket.rev # s
  IN IF (external /\ card.asg # ticket.asg) \/ (~external /\ ticket.asg # a)
     THEN /\ card' = [lane |-> "blocked", asg |-> Owner, rev |-> nextRev]
          /\ ticket' = card'
          /\ nextRev' = nextRev + 1 /\ gLegit' = Owner
          /\ rec' = [r EXCEPT !.run = NoRun]
     ELSE /\ rec' = [r EXCEPT !.run = NoRun]
          /\ UNCHANGED <<card, ticket, nextRev, gLegit>>

Resume ==
  /\ pc = "idle" /\ rec.run # NoRun
  /\ alive' = FALSE
  /\ LET ap == rec.apply
         planned == ap # NoApply /\ ~(Variant = "old-doneclear" /\ ap.kind = "done")
         current == Current(card, ap) /\ Current(ticket, ap)
     IN IF ~planned
        THEN /\ JudgeNoApply([rec EXCEPT !.apply = NoApply])
             /\ UNCHANGED <<gChain, gLast, gDone>>
        ELSE IF Variant = "old-recheck" /\ forbid /\ ap.kind = "handoff" /\ current
        THEN /\ card' = IF current THEN [lane |-> "blocked", asg |-> Owner, rev |-> nextRev] ELSE card
             /\ ticket' = IF current THEN card' ELSE ticket
             /\ rec' = [rec EXCEPT !.run = NoRun, !.apply = [kind |-> "blocked", lane |-> "blocked", asg |-> Owner, rev |-> nextRev],
                                   !.chain = Front(@)]
             /\ nextRev' = nextRev + 1 /\ gLegit' = Owner
             /\ UNCHANGED <<gChain, gLast, gDone>>
        ELSE IF current
        THEN /\ card' = Target(ap) /\ ticket' = Target(ap)
             /\ rec' = Finished(ap)
             /\ UNCHANGED <<nextRev, gLegit, gChain, gLast, gDone>>
        ELSE IF Variant = "old-drop"
        THEN /\ JudgeNoApply([rec EXCEPT !.apply = NoApply,
                                         !.chain = IF ap.kind = "handoff" THEN Front(@) ELSE @])
             /\ UNCHANGED <<gChain, gLast, gDone>>
        ELSE IF card.asg # ticket.asg /\ Variant # "spec-t4-nosplit"
        THEN \* T4: 本人の更新が書込みの途中に入り、カードと票の担当が食い違う → どちらにも渡さず Blocked
             /\ card' = [lane |-> "blocked", asg |-> Owner, rev |-> nextRev] /\ ticket' = card'
             /\ nextRev' = nextRev + 1 /\ gLegit' = Owner
             /\ rec' = Finished(ap)
             /\ UNCHANGED <<gChain, gLast, gDone>>
        ELSE /\ rec' = Finished(ap)  \* T4: 本人の指示が勝つ。成立した遷移は記録に残す
             /\ UNCHANGED <<card, ticket, nextRev, gLegit, gChain, gLast, gDone>>
  /\ pc' = "idle"
  /\ UNCHANGED <<forbid, appr, bad, stale>>

(* 担当の process の rev 無しの書換え（run 中、または runner の停止で取り残された間）。 *)
WorkerEdit ==
  /\ alive /\ rec.run # NoRun
  /\ \E x \in Agents : x # ticket.asg /\ ticket' = [ticket EXCEPT !.asg = x]
  /\ UNCHANGED <<card, rec, forbid, appr, pc, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

(* T7: 票の担当をカードへ写す（BOXP-814）。 *)
Project ==
  /\ pc = "idle"
  /\ Variant = "old-project" \/ (rec.run = NoRun /\ rec.apply = NoApply)
  /\ card.rev = ticket.rev /\ card.asg # ticket.asg
  /\ card' = [card EXCEPT !.asg = ticket.asg]
  /\ UNCHANGED <<ticket, rec, forbid, appr, pc, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

OwnerAssigned(x) ==
  /\ gLegit' = x
  /\ gChain' = IF x # gLast THEN 0 ELSE gChain
  /\ UNCHANGED <<gLast, gDone>>

OwnerReassign ==
  \E x \in Asg :
    /\ card' = [lane |-> "ready", asg |-> x, rev |-> nextRev] /\ ticket' = card'
    /\ nextRev' = nextRev + 1
    /\ OwnerAssigned(x)
    /\ UNCHANGED <<rec, forbid, appr, pc, alive, bad, stale>>

(* helper の lane だけの更新（担当は変えない。Done からの再開を含む）。 *)
OwnerLane ==
  /\ card' = [card EXCEPT !.lane = "ready", !.rev = nextRev]
  /\ ticket' = [ticket EXCEPT !.lane = "ready", !.rev = nextRev]
  /\ nextRev' = nextRev + 1
  /\ IF card.asg = ticket.asg THEN OwnerAssigned(card.asg) ELSE UNCHANGED <<gLegit, gChain, gLast, gDone>>
  /\ UNCHANGED <<rec, forbid, appr, pc, alive, bad, stale>>

OwnerForbid ==
  /\ ~forbid /\ forbid' = TRUE
  /\ UNCHANGED <<card, ticket, rec, appr, pc, alive, nextRev, gLegit, gChain, gLast, gDone, bad, stale>>

OwnerApprove ==
  /\ appr = 0 /\ appr' = 1 /\ gChain' = 0
  /\ UNCHANGED <<card, ticket, rec, forbid, pc, alive, nextRev, gLegit, gLast, gDone, bad, stale>>

(* run の外の Obsidian の手編集は本人の指示（BOXP-826 表 1）。 *)
OwnerHandEdit ==
  /\ pc = "idle" /\ rec.run = NoRun /\ rec.apply = NoApply
  /\ \E x \in Agents :
       /\ x # ticket.asg /\ ticket' = [ticket EXCEPT !.asg = x]
       /\ OwnerAssigned(x)
  /\ UNCHANGED <<card, rec, forbid, appr, pc, alive, nextRev, bad, stale>>

Next ==
  /\ Step
  /\ \/ Start \/ End \/ WriteCard \/ WriteTicket \/ Finish \/ Halt \/ Resume
     \/ WorkerEdit \/ Project
     \/ OwnerReassign \/ OwnerLane \/ OwnerForbid \/ OwnerApprove \/ OwnerHandEdit

SpecFormula == Init /\ [][Next]_vars

(* 性質 *)
NoUnapprovedStart == ~bad
ChainBounded == gChain <= Limit
DoneClears == ~stale
(* T3: 成立した行き先は、書き終えるか本人の新しい rev で終えるまで、別の行き先に替わらない。 *)
CommittedFinal == [][rec.apply # NoApply /\ rec'.apply # NoApply => rec'.apply = rec.apply]_vars
=============================================================================
