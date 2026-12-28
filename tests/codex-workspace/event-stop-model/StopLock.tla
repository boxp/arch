------------------------------ MODULE StopLock ------------------------------
EXTENDS Naturals, FiniteSets
\* Three producers: runner and diff for stop A, runner for distinct stop B.
\* The file lock protects both the read and write; crash releases it. A write
\* is atomic, and a retry starts the producer again. Outbox moves are abstracted.
P == {"runnerA", "diffA", "runnerB"}
Stop(p) == IF p = "runnerB" THEN "B" ELSE "A"
VARIABLES owner, pc, seen, counts
vars == <<owner, pc, seen, counts>>
Init == /\ owner = "none"
        /\ pc = [p \in P |-> "start"]
        /\ seen = [p \in P |-> FALSE]
        /\ counts = [s \in {"A", "B"} |-> 0]
Acquire(p) == /\ pc[p] = "start" /\ owner = "none"
              /\ owner' = p /\ pc' = [pc EXCEPT ![p] = "check"]
              /\ UNCHANGED <<seen, counts>>
Check(p) == /\ pc[p] = "check" /\ owner = p
            /\ seen' = [seen EXCEPT ![p] = counts[Stop(p)] > 0]
            /\ pc' = [pc EXCEPT ![p] = "write"]
            /\ UNCHANGED <<owner, counts>>
Write(p) == /\ pc[p] = "write" /\ owner = p
            /\ counts' = IF seen[p] THEN counts ELSE [counts EXCEPT ![Stop(p)] = @ + 1]
            /\ pc' = [pc EXCEPT ![p] = "release"]
            /\ UNCHANGED <<owner, seen>>
Release(p) == /\ pc[p] = "release" /\ owner = p
              /\ owner' = "none" /\ pc' = [pc EXCEPT ![p] = "done"]
              /\ UNCHANGED <<counts, seen>>
Crash(p) == /\ owner = p
            /\ owner' = "none" /\ pc' = [pc EXCEPT ![p] = "start"]
            /\ UNCHANGED <<counts, seen>>
Next == \E p \in P : Acquire(p) \/ Check(p) \/ Write(p) \/ Release(p) \/ Crash(p)
Spec == Init /\ [][Next]_vars
NoDuplicates == \A s \in {"A", "B"} : counts[s] <= 1
NoLost == (\A p \in P : pc[p] = "done") => (counts["A"] = 1 /\ counts["B"] = 1)
=============================================================================
