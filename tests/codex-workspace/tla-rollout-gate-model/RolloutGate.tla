----------------------------- MODULE RolloutGate -----------------------------
(***************************************************************************)
(* 更新の門（BOXP-1547）。実行器・門の Pod・Argo CD は別々に動き、実行器は *)
(* どこでも落ちる。仕様の正本: vault Projects/codex-workspace-restart/     *)
(* spec.md の R8・R11・R12・R14。                                          *)
(*                                                                         *)
(* 時間は粗い目盛りで進む。1・3 時間の段（R8）と、急ぎ・手動・Pod の替わ  *)
(* らない同期（R10・R13）は Lean のモデルが見る。                          *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS Lease,        \* 門が「待って」を聞かなくなってから、自分で開くまで（R11）
          Limit,        \* 待ち時間の上限（R8 の 4 時間）
          Hold,         \* 開けた後、新しい回を始めない長さ（R14）
          MaxRuns,
          Retries,      \* 譲った門の同期を、Argo CD が同じ版でやり直す回数（R12。本番は 5）
          SelfOpen,     \* 門は自分で開く（R11）
          HasLimit,     \* 上限で必ず開ける（R8）
          KeepClock,    \* 新しい画像でやり直しても、待ち時間を数え直さない（R12）
          HoldStarts,   \* 開けたら、新しい回を始めない（R14）
          RecordFirst   \* 先に「開けた」と記録し、それから開ける（R14）

VARIABLES
  argo,      \* 同期: "idle" "pull"（取得中） "gate"（門が立っている） "apply"（門が終わった）
  newer,     \* この同期の版より新しい画像が来ている
  tries,     \* この同期が、同じ版でやり直した回数
  file,      \* 門の Pod の中の合図: "none" "open" "superseded"
  quiet,     \* 最後に「待って」を聞いてからの時間
  up,        \* 実行器が動いている
  pc,        \* 見回りの段: "look" "note"（記録） "send"（門へ送る） "start"（回の開始）
  plan,      \* 今から送る合図
  planFor,   \* その合図は、今立っている門への物か
  clock,     \* 記録した待ち時間。NoClock = 待っている更新が無い
  sent,      \* 記録した合図
  sentFor,   \* その合図は、今立っている門への物か
  foreign,   \* その合図を送ったのは、前の Pod の実行器か
  held,      \* 「開ける」を記録してからの時間
  runs,      \* 動いている回の数
  acted,     \* この目盛りの間に、見回りが 1 回終わった
  \* ここから下は、性質を言うためだけの記録
  opened,    \* 実行器が門を開けてからの時間（Hold = 開けていないか、もう数えない）
  early,     \* 上限より前に開けた
  late,      \* 実行器が開けた後の Hold の間に始めた回がある
  bad,       \* そういう回を、更新が切った。または、切れ目で開けたのに回を切った
  steady,    \* 門が立ってから今まで、実行器はずっと動いている
  alone,     \* 門が自分で開いた。その時 steady だった
  parity     \* 更新が入るたびに反転する

vars == <<argo, newer, tries, file, quiet, up, pc, plan, planFor, clock, sent, sentFor, foreign, held, runs, acted,
          opened, early, late, bad, steady, alone, parity>>
gateVars == <<argo, newer, tries, file, quiet>>
fileVars == <<clock, sent, sentFor, foreign, held>>
ghost == <<opened, early, late, bad, steady, alone, parity>>

NoClock == Limit + 1
Min(a, b) == IF a < b THEN a ELSE b

TypeOK ==
  /\ argo \in {"idle", "pull", "gate", "apply"} /\ newer \in BOOLEAN /\ tries \in 0..Retries
  /\ file \in {"none", "open", "superseded"} /\ quiet \in 0..Lease
  /\ up \in BOOLEAN /\ pc \in {"look", "note", "send", "start"}
  /\ plan \in {"none", "open", "superseded"} /\ planFor \in BOOLEAN
  /\ clock \in 0..NoClock /\ sent \in {"none", "open", "superseded"} /\ sentFor \in BOOLEAN
  /\ foreign \in BOOLEAN /\ held \in 0..Hold /\ runs \in 0..MaxRuns /\ acted \in BOOLEAN
  /\ opened \in 0..Hold /\ {early, late, bad, steady, alone} \subseteq BOOLEAN /\ parity \in {0, 1}

Init ==
  /\ argo = "idle" /\ newer = FALSE /\ tries = 0 /\ file = "none" /\ quiet = 0
  /\ up = TRUE /\ pc = "look" /\ plan = "none" /\ planFor = FALSE
  /\ clock = NoClock /\ sent = "none" /\ sentFor = FALSE /\ foreign = FALSE /\ held = Hold
  /\ runs = 0 /\ acted = FALSE
  /\ opened = Hold /\ early = FALSE /\ late = FALSE /\ bad = FALSE /\ steady = FALSE /\ alone = FALSE /\ parity = 0

----------------------------------------------------------------------------
\* まわりの動き

Commit ==      \* lolice の main に新しい画像が入る。何度でも起きる
  /\ IF argo = "idle" THEN argo' = "pull" /\ newer' = FALSE ELSE argo' = argo /\ newer' = TRUE
  /\ UNCHANGED <<tries, file, quiet, up, pc, plan, planFor, runs, acted>> /\ UNCHANGED fileVars /\ UNCHANGED ghost

Pulled ==      \* 取得が終わり、新しい門が立つ
  /\ argo = "pull" /\ argo' = "gate" /\ file' = "none" /\ quiet' = 0
  /\ sentFor' = FALSE /\ planFor' = FALSE /\ steady' = up
  /\ UNCHANGED <<newer, tries, up, pc, plan, clock, sent, foreign, held, runs, acted, opened, early, late, bad, alone, parity>>

GateEnds ==    \* 門が「開ける」を見つけて終わる
  /\ argo = "gate" /\ file = "open" /\ argo' = "apply"
  /\ UNCHANGED <<newer, tries, file, quiet, up, pc, plan, planFor, runs, acted>> /\ UNCHANGED fileVars /\ UNCHANGED ghost

GateGivesUp == \* 門が失敗で終わる。同期は同じ版でやり直し、使い切ると最新の版で始まる
  /\ argo = "gate" /\ file = "superseded" /\ argo' = "pull"
  /\ IF tries < Retries THEN tries' = tries + 1 /\ newer' = newer ELSE tries' = 0 /\ newer' = FALSE
  /\ UNCHANGED <<file, quiet, up, pc, plan, planFor, runs, acted>> /\ UNCHANGED fileVars /\ UNCHANGED ghost

GateOpensAlone == \* 「待って」が絶えたので、自分で開く（R11）
  /\ SelfOpen /\ argo = "gate" /\ file = "none" /\ quiet >= Lease
  /\ argo' = "apply" /\ alone' = (alone \/ steady)
  /\ UNCHANGED <<newer, tries, file, quiet, up, pc, plan, planFor, runs, acted>> /\ UNCHANGED fileVars
  /\ UNCHANGED <<opened, early, late, bad, steady, parity>>

Replace ==     \* Deployment が替わり、古い Pod が消えて新しい Pod が立つ。新しい実行器は、動くとは限らない
  /\ argo = "apply"
  /\ bad' = (bad \/ (opened < Hold /\ (late \/ (early /\ runs > 0))))
  /\ runs' = 0 /\ late' = FALSE /\ opened' = Hold /\ early' = FALSE
  /\ foreign' = TRUE /\ up' \in BOOLEAN /\ pc' = "look" /\ plan' = "none" /\ planFor' = FALSE /\ acted' = FALSE
  /\ argo' = IF newer THEN "pull" ELSE "idle"
  /\ newer' = FALSE /\ tries' = 0 /\ parity' = 1 - parity
  /\ UNCHANGED <<file, quiet, clock, sent, sentFor, held, steady, alone>>

Crash ==       \* 実行器だけが落ちる（Pod は同じ）。抱えていた回も止まる
  /\ up /\ up' = FALSE /\ pc' = "look" /\ plan' = "none" /\ planFor' = FALSE /\ runs' = 0 /\ late' = FALSE /\ steady' = FALSE
  /\ UNCHANGED gateVars /\ UNCHANGED fileVars /\ UNCHANGED <<acted, opened, early, bad, alone, parity>>

Restart ==
  /\ ~up /\ up' = TRUE
  /\ UNCHANGED gateVars /\ UNCHANGED fileVars /\ UNCHANGED ghost /\ UNCHANGED <<pc, plan, planFor, runs, acted>>

RunEnds ==
  /\ runs > 0 /\ runs' = runs - 1 /\ late' = (late /\ runs' > 0)
  /\ UNCHANGED gateVars /\ UNCHANGED fileVars /\ UNCHANGED <<up, pc, plan, planFor, acted, opened, early, bad, steady, alone, parity>>

Time ==        \* 時間が進む。動いている実行器は、1 目盛りの間に見回りを 1 回は終える
  /\ ~up \/ (acted /\ pc = "look")
  /\ quiet' = Min(quiet + 1, Lease) /\ held' = Min(held + 1, Hold) /\ opened' = Min(opened + 1, Hold)
  /\ clock' = IF clock = NoClock THEN NoClock ELSE Min(clock + 1, Limit)
  /\ acted' = FALSE
  /\ UNCHANGED <<argo, newer, tries, file, up, pc, plan, planFor, sent, sentFor, foreign, runs, early, late, bad, steady, alone, parity>>

----------------------------------------------------------------------------
\* 実行器の見回り

Finished == sent = "open" /\ foreign /\ ~(argo = "gate" /\ sentFor)
Holding == HoldStarts /\ sent = "open" /\ ~foreign /\ held < Hold

Look ==
  /\ up /\ pc = "look"
  /\ LET clock0 == IF Finished THEN NoClock ELSE clock
         again == ~Finished /\ argo = "gate" /\ sentFor /\ sent # "none"
         c == IF clock0 = NoClock THEN 0 ELSE clock0
         act == IF again THEN sent
                ELSE IF HasLimit /\ c >= Limit THEN "open"
                ELSE IF newer THEN "superseded"
                ELSE IF runs = 0 THEN "open" ELSE "wait"
     IN IF argo # "gate"
        THEN /\ clock' = IF argo = "idle" /\ ~Holding THEN NoClock ELSE clock0
             /\ sent' = IF Finished \/ (argo = "idle" /\ ~Holding) THEN "none" ELSE sent
             /\ pc' = "start" /\ UNCHANGED <<plan, planFor, quiet>>
        ELSE /\ clock' = IF again THEN clock ELSE c
             /\ sent' = IF Finished \/ act = "wait" THEN "none" ELSE sent
             /\ IF act = "wait"
                THEN quiet' = 0 /\ pc' = "start" /\ UNCHANGED <<plan, planFor>>
                ELSE plan' = act /\ planFor' = TRUE /\ pc' = (IF RecordFirst THEN "note" ELSE "send") /\ UNCHANGED quiet
  /\ UNCHANGED <<argo, newer, tries, file, up, sentFor, foreign, held, runs, acted>> /\ UNCHANGED ghost

Note ==
  /\ up /\ pc = "note"
  /\ sent' = plan /\ sentFor' = planFor /\ foreign' = FALSE /\ held' = 0
  /\ clock' = IF plan = "superseded" /\ ~KeepClock THEN NoClock ELSE clock
  /\ pc' = IF RecordFirst THEN "send" ELSE "start"
  /\ UNCHANGED gateVars /\ UNCHANGED <<up, plan, planFor, runs, acted>> /\ UNCHANGED ghost

Send ==        \* 門の Pod がもう無ければ、何も起きない。「開ける」は「捨てる」に勝つ
  /\ up /\ pc = "send"
  /\ LET hit == argo = "gate" /\ planFor
         opens == hit /\ plan = "open" /\ file # "open"
     IN /\ file' = IF hit /\ file # "open" THEN plan ELSE file
        /\ opened' = IF opens THEN 0 ELSE opened
        /\ early' = IF opens THEN clock < Limit ELSE early
  /\ pc' = IF RecordFirst THEN "start" ELSE "note"
  /\ UNCHANGED <<argo, newer, tries, quiet, up, plan, planFor, runs, acted, late, bad, steady, alone, parity>> /\ UNCHANGED fileVars

Start ==       \* 回の開始。始める票が無いこともある
  /\ up /\ pc = "start"
  /\ \/ runs' = runs /\ late' = late
     \/ ~Holding /\ runs < MaxRuns /\ runs' = runs + 1 /\ late' = (late \/ opened < Hold)
  /\ pc' = "look" /\ acted' = TRUE /\ plan' = "none" /\ planFor' = FALSE
  /\ UNCHANGED gateVars /\ UNCHANGED fileVars /\ UNCHANGED <<up, opened, early, bad, steady, alone, parity>>

----------------------------------------------------------------------------
Argo == Pulled \/ GateEnds \/ GateGivesUp \/ GateOpensAlone \/ Replace
Runner == Look \/ Note \/ Send \/ Start
Next == Commit \/ Argo \/ Crash \/ Restart \/ RunEnds \/ Time \/ Runner

\* Argo CD と門は、いつかは進む。動いている実行器も進む。実行器が落ちて戻るのを何度繰り返しても、時間は進む（強い公平性）。
\* 新しい画像・実行器の停止と復帰・回の終わりには、何も期待しない（実行器は落ちたまま、回は終わらないままでもよい）。
Spec == Init /\ [][Next]_vars /\ WF_vars(Pulled) /\ WF_vars(GateEnds) /\ WF_vars(GateGivesUp) /\ WF_vars(GateOpensAlone)
             /\ WF_vars(Replace) /\ SF_vars(Time) /\ WF_vars(Runner)

----------------------------------------------------------------------------
\* 性質

\* 安全: 実行器が開けた更新は、開けた後に始めた回を切らない。切れ目で開けたなら、回を 1 本も切らない。
NoRunCutByOpening == ~bad

\* 安全: 実行器がずっと動いていれば、門が自分で開く事は無い。
NeverAloneWhileSteady == ~alone

\* 進行: 待っている更新は、いつか必ず入る。実行器が落ちたままでも、新しい画像が来続けても。
EveryUpdateGoesIn == /\ (argo # "idle" /\ parity = 0) ~> (parity = 1)
                     /\ (argo # "idle" /\ parity = 1) ~> (parity = 0)

\* 進行: 開けた後の開始止めは、いつか必ず解ける。
StartsComeBack == Holding ~> ~Holding
=============================================================================
