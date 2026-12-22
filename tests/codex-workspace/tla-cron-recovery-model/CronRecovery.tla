---------------------------- MODULE CronRecovery ----------------------------
\* BOXP-1228: one Codex Cron job, the resident scheduler container and the
\* workspace container of the same Pod. TLC explores every interleaving of the
\* scheduled start, the recovery at scheduler start-up, a manual run, normal
\* completion and container / Pod restarts at any step.
\*
\* Spec: vault Projects/codex-cron-recovery/spec.md
\* Three processes may run run-codex-cron.sh for the job:
\*   "T" scheduled tick, "R" recovery at scheduler start-up (both in the
\*   scheduler container), "M" manual run (workspace container).
\* Steps of one process: take the flock -> record interrupted runs -> run -> summary.
\* A restart kills every process of the container; the kernel drops their lock.
\*
\* Not modelled (see README.md): the retry window and the superseded/disabled rules
\* (table tests), a runner killed alone while its agent survives, file system loss.
EXTENDS Naturals, FiniteSets, Sequences

CONSTANTS
  MaxTicks, MaxManual, MaxCrashes,
  UseLock,        \* TRUE = recovery takes the job lock like every other run
  MarkFirst,      \* TRUE = the decision is written before the rerun starts
  NewestOnly,     \* TRUE = only the newest run of the job can be rerun
  RetryOfRetry    \* TRUE = an interrupted rerun is rerun again

Procs == {"T", "R", "M"}
SchedProcs == {"T", "R"}

VARIABLES
  up,        \* scheduler container is running
  pending,   \* start-up recovery not yet attempted
  lock,      \* "free" or the process that holds the flock
  pc,        \* [Procs -> {"idle","locked","claimed","running"}]
  cur,       \* [Procs -> run index, 0 = none]
  target,    \* run that recovery will rerun, 0 = none
  runs,      \* sequence of [trig, st, of]; st: running / open / ok / interrupted
  ticks, manuals, crashes

vars == <<up, pending, lock, pc, cur, target, runs, ticks, manuals, crashes>>

Trig(p) == CASE p = "T" -> "schedule" [] p = "R" -> "retry" [] p = "M" -> "manual"
RunIds == 1..Len(runs)
\* A run directory without summary.edn: its process lives ("running") or is gone ("open").
NoSummary(r) == runs[r].st \in {"running", "open"}

TypeOK ==
  /\ up \in BOOLEAN /\ pending \in BOOLEAN
  /\ lock \in Procs \cup {"free"}
  /\ pc \in [Procs -> {"idle", "locked", "claimed", "running"}]
  /\ \A p \in Procs : cur[p] \in 0..Len(runs)
  /\ target \in 0..Len(runs)

Init ==
  /\ up = TRUE /\ pending = TRUE /\ lock = "free"
  /\ pc = [p \in Procs |-> "idle"] /\ cur = [p \in Procs |-> 0] /\ target = 0
  /\ runs = <<>> /\ ticks = 0 /\ manuals = 0 /\ crashes = 0

\* ---- taking the lock ---------------------------------------------------------
\* When the lock is held the process exits 75 and nothing else happens. A scheduled
\* start first waits up to 30 s; here that is the same Tick taken at a later step.
Take(p) ==
  IF lock = "free"
    THEN lock' = p /\ pc' = [pc EXCEPT ![p] = "locked"]
    ELSE UNCHANGED <<lock, pc>>

Tick ==
  /\ up /\ ticks < MaxTicks /\ pc["T"] = "idle"
  /\ ticks' = ticks + 1 /\ Take("T")
  /\ UNCHANGED <<up, pending, cur, target, runs, manuals, crashes>>

Manual ==
  /\ manuals < MaxManual /\ pc["M"] = "idle"
  /\ manuals' = manuals + 1 /\ Take("M")
  /\ UNCHANGED <<up, pending, cur, target, runs, ticks, crashes>>

RecoverBegin ==
  /\ up /\ pending /\ pc["R"] = "idle"
  /\ pending' = FALSE
  /\ IF UseLock THEN Take("R")
     ELSE /\ pc' = [pc EXCEPT !["R"] = "locked"] /\ UNCHANGED lock
  /\ UNCHANGED <<up, cur, target, runs, ticks, manuals, crashes>>

\* ---- recording and starting ----------------------------------------------------
Mark(rs) == [r \in DOMAIN rs |-> IF rs[r].st \in {"running", "open"}
                                   THEN [rs[r] EXCEPT !.st = "interrupted"] ELSE rs[r]]
NewRun(p, of) == [trig |-> Trig(p), st |-> "running", of |-> of]

Start(p) ==
  /\ p \in {"T", "M"} /\ pc[p] = "locked"
  /\ runs' = Append(Mark(runs), NewRun(p, 0))
  /\ cur' = [cur EXCEPT ![p] = Len(runs) + 1]
  /\ pc' = [pc EXCEPT ![p] = "running"]
  /\ UNCHANGED <<up, pending, lock, target, ticks, manuals, crashes>>

\* Only a scheduled run is rerun, and only while it is the newest one (rule 4).
Rerunnable(r) ==
  /\ NoSummary(r) /\ (NewestOnly => r = Len(runs))
  /\ (runs[r].trig = "schedule" \/ (RetryOfRetry /\ runs[r].trig = "retry"))
Candidate ==
  IF \E r \in RunIds : Rerunnable(r)
    THEN CHOOSE r \in RunIds : Rerunnable(r) /\ \A q \in RunIds : Rerunnable(q) => q <= r
    ELSE 0

RecoverMark ==
  /\ pc["R"] = "locked"
  /\ IF Candidate = 0
       THEN /\ runs' = Mark(runs) /\ target' = 0
            /\ pc' = [pc EXCEPT !["R"] = "idle"]
            /\ lock' = IF lock = "R" THEN "free" ELSE lock
       ELSE /\ runs' = IF MarkFirst THEN Mark(runs) ELSE runs
            /\ target' = Candidate
            /\ pc' = [pc EXCEPT !["R"] = "claimed"]
            /\ UNCHANGED lock
  /\ UNCHANGED <<up, pending, cur, ticks, manuals, crashes>>

RecoverStart ==
  /\ pc["R"] = "claimed"
  /\ runs' = Append(runs, NewRun("R", target))
  /\ cur' = [cur EXCEPT !["R"] = Len(runs) + 1]
  /\ pc' = [pc EXCEPT !["R"] = "running"]
  /\ UNCHANGED <<up, pending, lock, target, ticks, manuals, crashes>>

Finish(p) ==
  /\ pc[p] = "running"
  /\ runs' = [r \in RunIds |->
       IF r = cur[p] THEN [runs[r] EXCEPT !.st = "ok"]
       ELSE IF p = "R" /\ r = target /\ NoSummary(r)
         THEN [runs[r] EXCEPT !.st = "interrupted"]   \* MarkFirst = FALSE records it late
         ELSE runs[r]]
  /\ pc' = [pc EXCEPT ![p] = "idle"] /\ cur' = [cur EXCEPT ![p] = 0]
  /\ target' = IF p = "R" THEN 0 ELSE target
  /\ lock' = IF lock = p THEN "free" ELSE lock
  /\ UNCHANGED <<up, pending, ticks, manuals, crashes>>

\* ---- restarts --------------------------------------------------------------------
Kill(ps) ==
  /\ runs' = [r \in RunIds |-> IF \E p \in ps : cur[p] = r
                                 THEN [runs[r] EXCEPT !.st = "open"] ELSE runs[r]]
  /\ pc' = [p \in Procs |-> IF p \in ps THEN "idle" ELSE pc[p]]
  /\ cur' = [p \in Procs |-> IF p \in ps THEN 0 ELSE cur[p]]
  /\ lock' = IF lock \in ps THEN "free" ELSE lock
  /\ target' = 0 /\ up' = FALSE /\ pending' = FALSE /\ crashes' = crashes + 1
  /\ UNCHANGED <<ticks, manuals>>

CrashScheduler == up /\ crashes < MaxCrashes /\ Kill(SchedProcs)
CrashPod == up /\ crashes < MaxCrashes /\ Kill(Procs)

Boot ==
  /\ ~up /\ up' = TRUE /\ pending' = TRUE
  /\ UNCHANGED <<lock, pc, cur, target, runs, ticks, manuals, crashes>>

Next ==
  \/ Tick \/ Manual \/ RecoverBegin \/ RecoverMark \/ RecoverStart
  \/ CrashScheduler \/ CrashPod \/ Boot
  \/ \E p \in Procs : Start(p) \/ Finish(p)

Spec == Init /\ [][Next]_vars
        /\ WF_vars(Boot) /\ WF_vars(RecoverBegin) /\ WF_vars(RecoverMark) /\ WF_vars(RecoverStart)
        /\ \A p \in Procs : WF_vars(Start(p)) /\ WF_vars(Finish(p))

\* ---- properties --------------------------------------------------------------------
\* C1: two runs of the job never execute at the same time.
NoOverlap == Cardinality({p \in Procs : pc[p] = "running"}) <= 1

\* C2: per scheduled start at most one rerun, counting reruns of reruns.
Root[r \in Nat] == IF r = 0 \/ r > Len(runs) THEN 0
                   ELSE IF runs[r].trig = "retry" THEN Root[runs[r].of] ELSE r
AtMostOneRerun ==
  \A r \in RunIds : runs[r].trig = "schedule" =>
    Cardinality({q \in RunIds : runs[q].trig = "retry" /\ Root[q] = r}) <= 1

\* C3: a run that is executing is never recorded as interrupted.
NoFalseInterrupt == \A p \in Procs : pc[p] = "running" => runs[cur[p]].st = "running"

\* C4: every run eventually gets a summary (ok or interrupted).
EventuallyRecorded == <>[](\A r \in RunIds : ~NoSummary(r))
=============================================================================
