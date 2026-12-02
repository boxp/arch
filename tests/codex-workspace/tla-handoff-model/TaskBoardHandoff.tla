---------------------------- MODULE TaskBoardHandoff ----------------------------
(* BOXP-826: run 終了時の担当引き継ぎ（Projects/task-board-assignment-integrity/spec.md
   「run 終了時の担当引き継ぎ」節）を、票 1 枚・runner 1 台で、旧 run・Owner の更新・
   担当 process の書き換え・HANDOFF・tick・計画停止と再開の全ての順序について調べる。
   票とカードは 1 つの (assignee, lane, rev) にまとめる（replica の後勝ち同期、helper と
   runner の別ロックは扱わない）。ticket lock は「run が idle でないこと」で表す
   （lock 自体の性質は ../tla-lock-model/ が受け持つ）。
   Variant: "spec" = 仕様どおり / "current" = 配備中の実装（rev だけを見る）/
   "proposal" = BOXP-824 案 R1（rev 無し変更を superseded で新担当へ）/
   "spec-no-resume-check" = 計画停止からの再開で担当変更を確かめない /
   "bad-nobasis" = 引き継ぎで Owner の【承認】を確かめない。 *)
EXTENDS Naturals

CONSTANTS Agents, Variant, MaxSteps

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
  run,       \* 旧 run: phase / agent / startRev / result / handoff
  cmd,       \* Owner helper の最後の担当指示（runner の引き継ぎで None に戻す）
  lastStart, \* 最後の着手: agent / src / cmd
  revertBad, \* 終了時担当 ≠ 開始時担当なのに開始時担当を書いた
  handBad,   \* 開始時担当と違う担当を、【承認】なしで runner が書いた
  steps

vars == <<assignee, src, lane, rev, revAssignee, approved, run, cmd, lastStart, revertBad, handBad, steps>>

Idle == [phase |-> "idle", agent |-> None, startRev |-> 0, result |-> None, handoff |-> None]

Init ==
  /\ assignee \in Agents
  /\ src = "owner"
  /\ lane = "ready"
  /\ rev = 0
  /\ revAssignee = assignee
  /\ approved = {}
  /\ run = Idle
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
  /\ run' = [phase |-> "running", agent |-> assignee, startRev |-> rev, result |-> None, handoff |-> None]
  /\ lane' = "inprog"
  /\ lastStart' = [agent |-> assignee, src |-> src, cmd |-> cmd]
  /\ Step
  /\ UNCHANGED <<assignee, src, rev, revAssignee, approved, cmd, revertBad, handBad>>

(* Owner 経路の helper update（新しい rev）。run 中でも run 外でも届く。 *)
OwnerHelper(x, l) ==
  /\ Bounded
  /\ assignee' = x /\ src' = "owner" /\ lane' = l /\ rev' = rev + 1 /\ revAssignee' = x /\ cmd' = x
  /\ Step
  /\ UNCHANGED <<approved, run, lastStart, revertBad, handBad>>

OwnerApprove(x) ==
  /\ Bounded /\ x \notin approved
  /\ approved' = approved \cup {x}
  /\ Step
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, run, cmd, lastStart, revertBad, handBad>>

(* Owner の Obsidian 手編集（rev は変わらない）。run 外なら BOXP-814 の現行どおり有効な指示。 *)
OwnerManual(x) ==
  /\ Bounded /\ x # assignee
  /\ assignee' = x
  /\ src' = IF run.phase = "idle" THEN "owner" ELSE "manual"
  /\ cmd' = None
  /\ Step
  /\ UNCHANGED <<lane, rev, revAssignee, approved, run, lastStart, revertBad, handBad>>

(* 担当の process が票の担当を直接書き換える（helper は拒否するので rev は変わらない）。 *)
AgentEdit(x) ==
  /\ Bounded /\ run.phase = "running" /\ x # assignee
  /\ assignee' = x /\ src' = "agent"
  /\ Step
  /\ UNCHANGED <<lane, rev, revAssignee, approved, run, cmd, lastStart, revertBad, handBad>>

Finish(res, h) ==
  /\ run.phase = "running"
  /\ run' = [run EXCEPT !.phase = "finished", !.result = res, !.handoff = h]
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, cmd, lastStart, revertBad, handBad, steps>>

Interrupt ==
  /\ run.phase = "running"
  /\ run' = [run EXCEPT !.phase = "interrupted"]
  /\ UNCHANGED <<assignee, src, lane, rev, revAssignee, approved, cmd, lastStart, revertBad, handBad, steps>>

(* superseded: runner は何も書かない。担当は rev と一緒に書かれた値なので ghost の src は owner。 *)
Keep == /\ src' = (IF assignee = revAssignee THEN "owner" ELSE src)
        /\ UNCHANGED <<assignee, lane, rev, revAssignee, revertBad, handBad>>

Block ==
  /\ assignee' = Owner /\ src' = "runner" /\ lane' = "blocked" /\ rev' = rev + 1 /\ revAssignee' = Owner

(* runner が担当 x を書く（lane l、新しい rev）。ghost で【承認】と巻き戻りを見る。 *)
WriteAssign(x, l, newRev) ==
  /\ assignee' = x /\ src' = "runner" /\ lane' = l
  /\ rev' = IF newRev THEN rev + 1 ELSE rev
  /\ revAssignee' = x

Ghosts(written) ==
  /\ revertBad' = (revertBad \/ (assignee # run.agent /\ written = run.agent))
  /\ handBad' = (handBad \/ (written \in Agents /\ written # run.agent /\ written \notin approved))

Normal ==
  CASE run.result = "continue" -> WriteAssign(run.agent, "ready", FALSE) /\ Ghosts(run.agent)
    [] run.result = "done"     -> WriteAssign(Owner, "done", TRUE) /\ Ghosts(Owner)
    [] OTHER                   -> Block /\ Ghosts(Owner)

Decide ==
  LET ext == rev # run.startRev
      b == assignee
      a == run.agent
      h == run.handoff
      basis(x) == IF Variant = "bad-nobasis" THEN TRUE ELSE x \in approved
  IN
  IF Variant = "current" THEN
    IF ext THEN Keep ELSE Normal
  ELSE IF Variant = "proposal" THEN
    IF ext THEN Keep
    ELSE IF b # a THEN
      (IF Valid(b) THEN WriteAssign(b, lane, TRUE) /\ Ghosts(b) ELSE Block /\ Ghosts(Owner))
    ELSE IF h # None /\ h # a THEN
      (IF h \in approved /\ run.result = "continue" THEN WriteAssign(h, "ready", TRUE) /\ Ghosts(h)
       ELSE Block /\ Ghosts(Owner))
    ELSE Normal
  ELSE \* spec 系: base = この rev と一緒に書かれた担当（rev 変化なしなら開始時担当）
    LET base == IF ext THEN revAssignee ELSE a IN
    IF b # base THEN
      (IF ~ext /\ b \in Agents /\ basis(b) THEN WriteAssign(b, lane, TRUE) /\ Ghosts(b) ELSE Block /\ Ghosts(Owner))
    ELSE IF ext THEN
      (IF Valid(b) THEN Keep ELSE Block /\ Ghosts(Owner))
    ELSE IF h # None /\ h # a THEN
      (IF h \in Agents /\ basis(h) /\ run.result = "continue" THEN WriteAssign(h, "ready", TRUE) /\ Ghosts(h)
       ELSE Block /\ Ghosts(Owner))
    ELSE Normal

(* 旧 run の完了処理（票ロックの中、1 手）。lock を外す。 *)
Commit ==
  /\ run.phase = "finished"
  /\ Decide
  /\ cmd' = IF assignee' \in Agents /\ assignee' # run.agent /\ rev = run.startRev THEN None ELSE cmd
  /\ run' = Idle
  /\ UNCHANGED <<approved, lastStart, steps>>

(* 計画停止で残った lock を次の owner が回収する。spec では、rev が変わらないまま担当が
   変わっていたら完了処理と同じく【承認】で決める（BOXP-826 の再開時確認）。 *)
Recover ==
  /\ run.phase = "interrupted"
  /\ LET base == IF rev = run.startRev THEN run.agent ELSE revAssignee IN
     IF Variant \in {"spec", "bad-nobasis"} /\ assignee # base THEN
       (IF rev = run.startRev /\ assignee \in Agents /\ (Variant = "bad-nobasis" \/ assignee \in approved)
          THEN WriteAssign(assignee, lane, TRUE) /\ Ghosts(assignee)
          ELSE Block /\ Ghosts(Owner))
     ELSE IF assignee = base
       THEN src' = "runner" /\ UNCHANGED <<assignee, lane, rev, revAssignee, revertBad, handBad>>
     ELSE UNCHANGED <<assignee, src, lane, rev, revAssignee, revertBad, handBad>>
  /\ cmd' = IF assignee' \in Agents /\ assignee' # run.agent /\ rev = run.startRev THEN None ELSE cmd
  /\ run' = Idle
  /\ UNCHANGED <<approved, lastStart, steps>>

Next ==
  \/ Tick
  \/ \E x \in Values, l \in {"ready", "inprog"} : OwnerHelper(x, l)
  \/ \E x \in Agents : OwnerApprove(x)
  \/ \E x \in Values : OwnerManual(x)
  \/ \E x \in Values : AgentEdit(x)
  \/ \E res \in {"continue", "done", "blocked"}, h \in Agents \cup {None} : Finish(res, h)
  \/ Interrupt
  \/ Commit
  \/ Recover

SpecFormula == Init /\ [][Next]_vars

TypeOK ==
  /\ assignee \in Values
  /\ src \in {"owner", "runner", "agent", "manual"}
  /\ lane \in {"ready", "inprog", "blocked", "done"}
  /\ run.phase \in {"idle", "running", "finished", "interrupted"}

(* 担当の process が自分で書いた担当は、そのままでは着手しない。 *)
NoUnapprovedStart == lastStart.src # "agent"
(* 終了時担当が開始時担当と違うとき、開始時担当へ戻さない（BOXP-822 型の巻き戻り）。 *)
NoSilentRevert == ~revertBad
(* 開始時担当と違う担当を runner が書くのは、Owner の【承認】がある担当だけ。 *)
HandoffOnlyApproved == ~handBad
(* Owner helper の担当指示の後、次に着手するのはその担当だけ（旧担当が戻らない）。 *)
NoRollback == lastStart.cmd = None \/ lastStart.agent = lastStart.cmd
=============================================================================
