---- MODULE Delivery ----
EXTENDS Naturals
VARIABLES phase, holders, accepted
vars == <<phase, holders, accepted>>
Clients == {1,2}
Init == phase = "absent" /\ holders = {} /\ accepted = 0
Record == phase = "absent" /\ phase' = "pending" /\ UNCHANGED <<holders,accepted>>
Claim(i) == phase = "pending" /\ phase' = "sending" /\ holders' = holders \cup {i} /\ UNCHANGED accepted
Release(i) == i \in holders /\ phase' = "pending" /\ holders' = holders \ {i} /\ UNCHANGED accepted
Accept(i) == i \in holders /\ holders' = holders \ {i} /\ accepted' = accepted + 1 /\ UNCHANGED phase
Crash(i) == i \in holders /\ holders' = holders \ {i} /\ UNCHANGED <<phase,accepted>>
Mark == phase = "sending" /\ accepted = 1 /\ phase' = "sent" /\ UNCHANGED <<holders,accepted>>
Cancel == phase = "pending" /\ phase' = "cancelled" /\ UNCHANGED <<holders,accepted>>
Next == Record \/ Cancel \/ Mark \/ (\E i \in Clients: Claim(i) \/ Release(i) \/ Accept(i) \/ Crash(i))
Safe == accepted <= 1 /\ (accepted > 0 => phase \in {"sending","sent"}) /\ (phase = "sent" => accepted = 1)
====
