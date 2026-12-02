---------------------------- MODULE TaskBoardHandoff ----------------------------
(* BOXP-826 / BOXP-918: run 終了時の担当引き継ぎと、担当の判断による別モデルへの移譲
   （Projects/task-board-assignment-integrity/spec.md 「担当の判断による別モデルへの引き継ぎ」節
   と「run 終了時の担当引き継ぎ」節）を、票 1 枚・runner 1 台で、旧 run・Owner の更新・
   担当 process の書き換え・HANDOFF・引き継ぎ不可の登録・tick・計画停止と再開・移譲の書込み途中の
   停止の全ての順序について調べる。
   票とカードは 1 つの (assignee, lane, rev) にまとめる（replica の後勝ち同期、helper と
   runner の別ロックは扱わない）。ticket lock は「run が idle でないこと」で表す
   （lock 自体の性質は ../tla-lock-model/ が受け持つ）。
   H1（形式）・H3（起動できる担当か）・H6（停滞レビュー）・H8（利用枠）は 1 回の判定で決まる入力なので
   表のテスト（task-board-handoff-test.bb）が受け持ち、ここでは引き継ぎ先 = Agents とする。
   Variant: "spec" = 仕様どおり / "current" = 配備中の実装（rev だけを見る、HANDOFF なし）/
   "spec-no-resume-check" = 計画停止からの再開で担当変更を確かめない /
   "bad-nobasis" = 票の直接変更で Owner の【承認】を確かめない /
   "bad-nochain" = 移譲連鎖の上限を見ない / "bad-ignore-owner" = 本人指定（禁止・引き継ぎ先）を見ない /
   "bad-ext-handoff" = run 中の Owner の rev 付き更新があっても HANDOFF を使う /
   "bad-stale-plan" = 書込み途中で止まった移譲を、その後の Owner の更新があっても書き直す。 *)
EXTENDS Naturals

CONSTANTS Agents, Variant, MaxSteps, Limit

Owner == "boxp"
Bad == "bad"
None == "none"
Values == Agents \cup {Owner, Bad}
Valid(v) == v \in Agents \cup {Owner}

VARIABLES
  assignee,  \* 票の担当（完了処理の後は票＝カード）
  src,       \* 今の担当を書いたもの: "owner" | "runner" | "agent" | "manual"
  lane,      \* "ready" | "inprog" | "blocked" | "done"
  rev,       \* 担当の改訂（helper と runner が新しい値を書く）
  revAssignee, \* その rev と一緒に書かれた担当（実装ではカードの assignee::。run 中は投影しない）
  approved,  \* Conditions にある Owner の【承認】「引き継ぎ先: X」
  forbid,    \* Conditions の「引き継ぎ不可」（Owner も担当自身も登録できる）
  run,       \* 旧 run: phase / agent / startRev / result / handoff / planRev
  chain,     \* runner の移譲連鎖の記録（handoff-chains/<票>.edn）: 長さ
  chainTo,   \*   最後の移譲先
  chainBasis, \*  最後の移譲の時点の【承認】
  ownerChain, \* ghost: 本人の最後の指示以降に runner が行った移譲の数
  cmd,       \* Owner helper の最後の担当指示（runner の引き継ぎで None に戻す）
  lastStart, \* 最後の着手: agent / src / cmd
  revertBad, \* 終了時担当 ≠ 開始時担当なのに開始時担当を書いた
  handBad,   \* 開始時担当と違う担当を、正式な経路以外で runner が書いた
  steps

vars == <<assignee, src, lane, rev, revAssignee, approved, forbid, run, chain, chainTo, chainBasis,
          ownerChain, cmd, lastStart, revertBad, handBad, steps>>
chainVars == <<chain, chainTo, chainBasis>>

Idle == [phase |-> "idle", agent |-> None, startRev |-> 0, result |-> None, handoff |-> None, planRev |-> 0, seenRev |-> 0]

Init ==
  /\ assignee \in Agents
  /\ src = "owner"
  /\ lane = "ready"
  /\ rev = 0
  /\ revAssignee = assignee
  /\ approved = {}
  /\ forbid = FALSE
  /\ run = Idle
  /\ chain = 0 /\ chainTo = None /\ chainBasis = {}
  /\ ownerChain = 0
  /\ cmd = None
  /\ lastStart = [agent |-> None, src |-> None, cmd |-> None]
  /\ revertBad = FALSE
  /\ handBad = FALSE
  /\ steps = 0

Step == steps' = steps + 1
Bounded == steps < MaxSteps

(* lock が空いていて、担当が起動できる担当のときだけ着手する。 *)
Tick ==
  /\ Bounded
  /\ run.phase = "idle"
  /\ lane \in {"ready", "inprog"}
  /\ assignee \in Agents
  /\ run' = [phase |-> "running", agent |-> assignee, startRev |-> rev, result |-> None, handoff |-> None, planRev |-> 0, seenRev |-> 0]
  /\ lane' = "inprog"
  /\ lastStart' = [agent |-> assignee, src |-> src, cmd |-> cmd]
  /\ Step
  /\ UNCHANGED <<assignee, src, rev, revAssignee, approved, forbid, chainVars, ownerChain, cmd, revertBad, handBad>>

(* Owner 経路の helper update（新しい rev）。run 中でも run 外でも届く。本人の指示なので ghost の連鎖を 0 に。 *)
OwnerHelper(x, l) ==
  /\ Bounded
  /\ assignee' = x /\ src' = "owner" /\ lane' = l /\ rev' = rev + 1 /\ revAssignee' = x /\ cmd' = x
  /\ ownerChain' = 0
  /\ Step
  /\ UNCHANGED <<approved, forbid, run, chainVars, lastStart, revertBad, handBad>>

OwnerApprove(x) ==
  /\ Bounded /\ x \notin approved
  /\ approved' = approved \cup {x}
  /\ ownerChain' = 0
  /\ Step
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, forbid, run, chainVars, cmd, lastStart, revertBad, handBad>>

(* 「引き継ぎ不可」の登録（Owner の【承認】でも担当自身の【制約】でもよい。狭めるだけ）。 *)
Forbid ==
  /\ Bounded /\ ~forbid
  /\ forbid' = TRUE
  /\ Step
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, run, chainVars, ownerChain, cmd, lastStart, revertBad, handBad>>

(* Owner の Obsidian 手編集（rev は変わらない）。run 外なら BOXP-814 の現行どおり有効な指示。 *)
OwnerManual(x) ==
  /\ Bounded /\ x # assignee
  /\ assignee' = x
  /\ src' = IF run.phase = "idle" THEN "owner" ELSE "manual"
  /\ ownerChain' = IF run.phase = "idle" THEN 0 ELSE ownerChain
  /\ cmd' = None
  /\ Step
  /\ UNCHANGED <<lane, rev, revAssignee, approved, forbid, run, chainVars, lastStart, revertBad, handBad>>

(* 担当の process が票の担当を直接書き換える（helper は拒否するので rev は変わらない）。 *)
AgentEdit(x) ==
  /\ Bounded /\ run.phase = "running" /\ x # assignee
  /\ assignee' = x /\ src' = "agent"
  /\ Step
  /\ UNCHANGED <<lane, rev, revAssignee, approved, forbid, run, chainVars, ownerChain, cmd, lastStart, revertBad, handBad>>

Finish(res, h) ==
  /\ run.phase = "running"
  /\ run' = [run EXCEPT !.phase = "finished", !.result = res, !.handoff = h]
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, forbid, chainVars, ownerChain, cmd, lastStart, revertBad, handBad, steps>>

Interrupt ==
  /\ run.phase = "running"
  /\ run' = [run EXCEPT !.phase = "interrupted"]
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, forbid, chainVars, ownerChain, cmd, lastStart, revertBad, handBad, steps>>

(* superseded: runner は何も書かない。担当は rev と一緒に書かれた値なので ghost の src は owner。 *)
Keep == /\ src' = (IF assignee = revAssignee THEN "owner" ELSE src)
        /\ UNCHANGED <<assignee, lane, rev, revAssignee, revertBad, handBad>>

Block ==
  /\ assignee' = Owner /\ src' = "runner" /\ lane' = "blocked" /\ rev' = rev + 1 /\ revAssignee' = Owner

(* runner が担当 x を書く（lane l、新しい rev）。 *)
WriteAssign(x, l, newRev) ==
  /\ assignee' = x /\ src' = "runner" /\ lane' = l
  /\ rev' = IF newRev THEN rev + 1 ELSE rev
  /\ revAssignee' = x

(* 正式な経路（ghost 側の定義。判定の式とは別に仕様の言葉から書く）:
   - 票の直接変更（rev なし）で、Owner の【承認】引き継ぎ先がその担当にある
   - HANDOFF: rev の変化なし・担当の変化なし・continue・本人指定に反しない・連鎖が上限未満 *)
EffChain(a) == IF a = chainTo /\ approved \subseteq chainBasis THEN chain ELSE 0
OwnerAllows(x) == ~forbid /\ (approved = {} \/ x \in approved)
FormalHandoff(x) ==
  /\ rev = run.startRev /\ assignee = run.agent /\ run.handoff = x /\ run.result = "continue"
  /\ OwnerAllows(x) /\ EffChain(run.agent) < Limit
Formal(x) == x \in approved \/ FormalHandoff(x)

Ghosts(written) ==
  /\ revertBad' = (revertBad \/ (assignee # run.agent /\ written = run.agent))
  /\ handBad' = (handBad \/ (written \in Agents /\ written # run.agent /\ ~Formal(written)))

Normal ==
  CASE run.result = "continue" -> WriteAssign(run.agent, "ready", FALSE) /\ Ghosts(run.agent)
    [] run.result = "done"     -> WriteAssign(Owner, "done", TRUE) /\ Ghosts(Owner)
    [] OTHER                   -> Block /\ Ghosts(Owner)

(* 実装の判定（handoff-decision）。bad 系はそれぞれ 1 つの確認を抜く。 *)
HandoffOK(h) ==
  /\ h \in Agents /\ run.result = "continue"
  /\ (Variant = "bad-ignore-owner" \/ OwnerAllows(h))
  /\ (Variant = "bad-nochain" \/ EffChain(run.agent) < Limit)

(* 移譲は行き先を先に記録し（phase "planned"）、ApplyPlan で票とカードへ書く。 *)
PlanHandoff(h) ==
  /\ run' = [run EXCEPT !.phase = "planned", !.handoff = h, !.planRev = rev + 1, !.seenRev = rev]
  /\ chain' = EffChain(run.agent) + 1 /\ chainTo' = h /\ chainBasis' = approved
  /\ ownerChain' = ownerChain + 1
  /\ handBad' = (handBad \/ ~Formal(h))
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, revertBad>>

Decide ==
  LET ext == rev # run.startRev
      b == assignee
      a == run.agent
      h == run.handoff
      basis(x) == IF Variant = "bad-nobasis" THEN TRUE ELSE x \in approved
  IN
  IF Variant = "current" THEN
    IF ext THEN Keep ELSE Normal
  ELSE \* spec 系: base = この rev と一緒に書かれた担当（rev 変化なしなら開始時担当）
    LET base == IF ext THEN revAssignee ELSE a IN
    IF b # base THEN
      (IF ~ext /\ b \in Agents /\ basis(b) THEN WriteAssign(b, lane, TRUE) /\ Ghosts(b) ELSE Block /\ Ghosts(Owner))
    ELSE IF ext /\ ~(Variant = "bad-ext-handoff" /\ h # None /\ h # a /\ b = a) THEN
      (IF Valid(b) THEN Keep ELSE Block /\ Ghosts(Owner))
    ELSE IF h # None /\ h # a THEN
      (IF HandoffOK(h) THEN FALSE ELSE Block /\ Ghosts(Owner))
    ELSE Normal

(* 票の直接変更（【承認】あり、rev なし）は担当 process の書換えと区別できないので、連鎖を数え直さず続ける。 *)
DirectChain ==
  LET direct == assignee' \in Agents /\ assignee' # run.agent /\ rev = run.startRev IN
  /\ chain' = IF run.result = "done" /\ lane' = "done" THEN 0 ELSE IF direct THEN EffChain(run.agent) ELSE chain
  /\ chainTo' = IF direct THEN assignee' ELSE chainTo
  /\ chainBasis' = chainBasis

IsPlan ==
  LET ext == rev # run.startRev IN
  /\ Variant # "current"
  /\ run.handoff # None /\ run.handoff # run.agent
  /\ assignee = run.agent
  /\ (~ext \/ Variant = "bad-ext-handoff")
  /\ HandoffOK(run.handoff)

(* 旧 run の完了処理（票ロックの中、1 手）。移譲以外は lock を外す。 *)
Commit ==
  /\ run.phase = "finished"
  /\ IF IsPlan
       THEN PlanHandoff(run.handoff) /\ UNCHANGED <<approved, forbid, cmd, lastStart, steps>>
       ELSE /\ Decide
            /\ DirectChain
            /\ UNCHANGED ownerChain
            /\ cmd' = IF assignee' \in Agents /\ assignee' # run.agent /\ rev = run.startRev THEN None ELSE cmd
            /\ run' = Idle
            /\ UNCHANGED <<approved, forbid, lastStart, steps>>

(* 記録した行き先を同じ rev で書く。途中で止まる（PlanStall）と次の lock の再開時確認がこれを行う。
   その間に Owner の新しい rev があれば行き先を捨てて Owner の指示に従う（bad-stale-plan は捨てない）。 *)
ApplyPlan ==
  /\ run.phase \in {"planned", "plan-stalled"}
  /\ IF rev \in {run.seenRev, run.planRev} \/ Variant = "bad-stale-plan"
       THEN /\ assignee' = run.handoff /\ src' = "runner" /\ lane' = "ready" /\ rev' = run.planRev /\ revAssignee' = run.handoff
            /\ cmd' = IF run.seenRev = run.startRev /\ rev \in {run.seenRev, run.planRev} THEN None ELSE cmd
       ELSE /\ src' = (IF assignee = revAssignee THEN "owner" ELSE src)
            /\ UNCHANGED <<assignee, lane, rev, revAssignee, cmd>>
  /\ run' = Idle
  /\ UNCHANGED <<approved, forbid, chainVars, ownerChain, lastStart, revertBad, handBad, steps>>

PlanStall ==
  /\ run.phase = "planned"
  /\ run' = [run EXCEPT !.phase = "plan-stalled"]
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, forbid, chainVars, ownerChain, cmd, lastStart, revertBad, handBad, steps>>

(* 計画停止で残った lock を次の owner が回収する。spec では、rev が変わらないまま担当が
   変わっていたら完了処理と同じく【承認】で決める（BOXP-826 の再開時確認）。HANDOFF は無い。 *)
Recover ==
  /\ run.phase = "interrupted"
  /\ LET base == IF rev = run.startRev THEN run.agent ELSE revAssignee IN
     IF Variant \in {"spec", "bad-nobasis", "bad-nochain", "bad-ignore-owner", "bad-ext-handoff", "bad-stale-plan"} /\ assignee # base THEN
       (IF rev = run.startRev /\ assignee \in Agents /\ (Variant = "bad-nobasis" \/ assignee \in approved)
          THEN WriteAssign(assignee, lane, TRUE) /\ Ghosts(assignee)
          ELSE Block /\ Ghosts(Owner))
     ELSE IF assignee = base
       THEN src' = "runner" /\ UNCHANGED <<assignee, lane, rev, revAssignee, revertBad, handBad>>
     ELSE UNCHANGED <<assignee, src, lane, rev, revAssignee, revertBad, handBad>>
  /\ cmd' = IF assignee' \in Agents /\ assignee' # run.agent /\ rev = run.startRev THEN None ELSE cmd
  /\ DirectChain
  /\ run' = Idle
  /\ UNCHANGED <<approved, forbid, ownerChain, lastStart, steps>>

Next ==
  \/ Tick
  \/ \E x \in Values, l \in {"ready", "inprog"} : OwnerHelper(x, l)
  \/ \E x \in Agents : OwnerApprove(x)
  \/ Forbid
  \/ \E x \in Values : OwnerManual(x)
  \/ \E x \in Values : AgentEdit(x)
  \/ \E res \in {"continue", "done", "blocked"}, h \in Agents \cup {Bad, None} : Finish(res, h)
  \/ Interrupt
  \/ Commit
  \/ ApplyPlan
  \/ PlanStall
  \/ Recover

SpecFormula == Init /\ [][Next]_vars

TypeOK ==
  /\ assignee \in Values
  /\ src \in {"owner", "runner", "agent", "manual"}
  /\ lane \in {"ready", "inprog", "blocked", "done"}
  /\ run.phase \in {"idle", "running", "finished", "interrupted", "planned", "plan-stalled"}
  /\ chain \in Nat /\ ownerChain \in Nat

(* 担当の process が自分で書いた担当は、そのままでは着手しない。 *)
NoUnapprovedStart == lastStart.src # "agent"
(* 終了時担当が開始時担当と違うとき、開始時担当へ戻さない（BOXP-822 型の巻き戻り）。 *)
NoSilentRevert == ~revertBad
(* 開始時担当と違う担当を runner が書くのは、Owner の【承認】がある直接変更か、正式な HANDOFF だけ。 *)
HandoffOnlyFormal == ~handBad
(* 本人の指示の間の移譲は上限以下。 *)
ChainBounded == ownerChain <= Limit
(* Owner helper の担当指示の後、次に着手するのはその担当だけ（旧担当・移譲先が割り込まない）。 *)
OwnerWins == lastStart.cmd = None \/ lastStart.agent = lastStart.cmd
=============================================================================
