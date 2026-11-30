---------------------------- MODULE NotifyRedelivery ----------------------------
\* BOXP-844: one Task Board notification, the dispatcher (task_board_events.bb),
\* Hermes (webhook admission + agent processing, restartable) and the boxp-notify
\* send gate. TLC explores every interleaving of these three.
\*
\* What is modelled (spec: Projects/task-board-events/spec.md, rules A/B/C):
\*   - The dispatcher sends one id; the response may be lost after Hermes admitted it.
\*   - Hermes admits an id once. A resend of the same id with the same body is a
\*     duplicate (200, nothing new runs); with a different body it is a conflict (503).
\*   - A Hermes restart turns every running admission into "unknown": never replayed.
\*   - Processing writes the handled marker, then the final reply. The gate sends the
\*     reply unless the id is claimed, in which case it is held (receipt "held").
\*   - After the handle timeout without marker/receipt the dispatcher claims the id
\*     (rule B2), and after the grace redelivers under a derived id (rule B1).
\*   - Redeliveries exhausted or sends exhausted: report the loss once, outside
\*     Hermes (rule C), and claim every id so a late reply is held.
\*   - The existing digest path (held receipt, or a marker without a receipt at the
\*     timeout) is abstracted as one atomic "claim all ids and send the digest".
\*
\* Not modelled (see README): vault sync delay (assumed shorter than the grace),
\* the "uncertain" receipt, the agent choosing [SILENT], several notifications,
\* the morning digest's own retries, Hermes being down longer than the send budget.
EXTENDS Naturals, FiniteSets

CONSTANTS
  MaxRd,          \* redeliveries allowed (CODEX_TASK_BOARD_EVENT_MAX_REDELIVERIES)
  MaxAttempts,    \* sends per delivery before failed/ (CODEX_TASK_BOARD_EVENT_MAX_ATTEMPTS)
  MaxRestarts,    \* Hermes restarts in one behaviour
  MaxLost,        \* lost responses in one behaviour
  ChangeBody,     \* TRUE = each resend changes the body (attempt/redelivery in it)
  DerivedId,      \* TRUE = a redelivery uses a new id derived from the original
  UseClaim,       \* TRUE = claim the old id and wait the grace before redelivering
  ReportLost,     \* TRUE = report an undeliverable notification outside Hermes
  SlowProcessing  \* TRUE = the handle timeout may fire while Hermes is still processing

Ids == 0..MaxRd
Terminal == {"handled", "digested", "reported", "silent-loss"}

VARIABLES
  up, restarts, lostResp,
  adm,       \* [Ids -> {"none","running","unknown","done"}]
  body,      \* [Ids -> Nat] body version admitted
  marker,    \* [Ids -> BOOLEAN]
  receipt,   \* [Ids -> {"none","sent","held"}]
  claim,     \* [Ids -> BOOLEAN]
  sent, digest, lostReport,
  ph, cur, att, rd

vars == <<up, restarts, lostResp, adm, body, marker, receipt, claim,
          sent, digest, lostReport, ph, cur, att, rd>>

TypeOK ==
  /\ up \in BOOLEAN /\ restarts \in 0..MaxRestarts /\ lostResp \in 0..MaxLost
  /\ adm \in [Ids -> {"none", "running", "unknown", "done"}]
  /\ marker \in [Ids -> BOOLEAN]
  /\ receipt \in [Ids -> {"none", "sent", "held"}]
  /\ claim \in [Ids -> BOOLEAN]
  /\ ph \in {"pending", "accepted", "claimed", "failed", "unhandled"} \cup Terminal
  /\ cur \in Ids /\ att \in 0..MaxAttempts /\ rd \in 0..MaxRd

Init ==
  /\ up = TRUE /\ restarts = 0 /\ lostResp = 0
  /\ adm = [i \in Ids |-> "none"] /\ body = [i \in Ids |-> 0]
  /\ marker = [i \in Ids |-> FALSE] /\ receipt = [i \in Ids |-> "none"]
  /\ claim = [i \in Ids |-> FALSE]
  /\ sent = 0 /\ digest = 0 /\ lostReport = 0
  /\ ph = "pending" /\ cur = 0 /\ att = 0 /\ rd = 0

BodyNow == IF ChangeBody THEN att + rd * MaxAttempts ELSE 0

Unchanged_H == UNCHANGED <<up, restarts, marker, receipt, sent>>

\* ---- dispatcher: send ------------------------------------------------------
\* A send that fails (lost response, conflict) uses one attempt; the last one moves to failed/.
FailAttempt ==
  /\ att' = att + 1
  /\ ph' = IF att + 1 >= MaxAttempts THEN "failed" ELSE "pending"

\* Hermes down: the send budget (about 6 h) outlasts a restart, so the dispatcher just waits.
SendNew ==
  /\ ph = "pending" /\ up /\ adm[cur] = "none"
  /\ adm' = [adm EXCEPT ![cur] = "running"] /\ body' = [body EXCEPT ![cur] = BodyNow]
  /\ \/ /\ ph' = "accepted" /\ UNCHANGED <<att, lostResp>>
     \/ /\ lostResp < MaxLost /\ lostResp' = lostResp + 1 /\ FailAttempt
  /\ UNCHANGED <<up, restarts, marker, receipt, claim, sent, digest, lostReport, cur, rd>>

SendAgain ==
  /\ ph = "pending" /\ up /\ adm[cur] # "none"
  /\ IF body[cur] = BodyNow
       THEN \/ /\ ph' = "accepted" /\ UNCHANGED <<att, lostResp>>     \* duplicate (200)
            \/ /\ lostResp < MaxLost /\ lostResp' = lostResp + 1 /\ FailAttempt
       ELSE /\ FailAttempt /\ UNCHANGED lostResp                        \* admission_conflict (503)
  /\ UNCHANGED <<up, restarts, adm, body, marker, receipt, claim, sent, digest, lostReport, cur, rd>>

\* ---- dispatcher: reconcile an accepted delivery ----------------------------
Keep == UNCHANGED <<up, restarts, lostResp, adm, body, marker, receipt, sent, lostReport, cur, att, rd>>

GotSent ==
  /\ ph \in {"accepted", "claimed"} /\ receipt[cur] = "sent"
  /\ ph' = "handled" /\ UNCHANGED <<claim, digest>> /\ Keep

\* Existing path: a held report, or a marker without any receipt at the timeout, goes to
\* the morning digest, which claims the event before it sends (its own grace).
ToDigest ==
  /\ ph \in {"accepted", "claimed"}
  /\ \/ receipt[cur] = "held"
     \/ marker[cur] /\ receipt[cur] = "none"
  /\ claim' = [i \in Ids |-> TRUE] /\ digest' = digest + 1 /\ ph' = "digested" /\ Keep

\* Handle timeout, no marker, no receipt (any time: processing may still be running).
Timeout ==
  /\ ph = "accepted" /\ ~marker[cur] /\ receipt[cur] = "none"
  /\ (SlowProcessing \/ adm[cur] # "running")
  /\ IF rd < MaxRd
       THEN IF UseClaim
              THEN /\ claim' = [claim EXCEPT ![cur] = TRUE] /\ ph' = "claimed"
                   /\ UNCHANGED <<cur, att, rd>>
              ELSE /\ ph' = "pending" /\ rd' = rd + 1 /\ att' = 0
                   /\ cur' = IF DerivedId THEN cur + 1 ELSE cur
                   /\ UNCHANGED claim
       ELSE /\ ph' = "unhandled" /\ UNCHANGED <<claim, cur, att, rd>>
  /\ UNCHANGED <<up, restarts, lostResp, adm, body, marker, receipt, sent, digest, lostReport>>

\* After the grace the claim is visible to the gate (assumption) and still nothing came.
Redeliver ==
  /\ ph = "claimed" /\ ~marker[cur] /\ receipt[cur] = "none"
  /\ ph' = "pending" /\ rd' = rd + 1 /\ att' = 0
  /\ cur' = IF DerivedId THEN cur + 1 ELSE cur
  /\ UNCHANGED <<up, restarts, lostResp, adm, body, marker, receipt, claim, sent, digest, lostReport>>

\* failed/ or unhandled/: report once unless some id was sent; claim every id.
GiveUp ==
  /\ ph \in {"failed", "unhandled"}
  /\ IF \E i \in Ids : receipt[i] = "sent"
       THEN /\ ph' = "handled" /\ UNCHANGED <<claim, lostReport>>
       ELSE IF ReportLost
              THEN /\ ph' = "reported" /\ lostReport' = lostReport + 1
                   /\ claim' = [i \in Ids |-> TRUE]
              ELSE /\ ph' = "silent-loss" /\ UNCHANGED <<claim, lostReport>>
  /\ UNCHANGED <<up, restarts, lostResp, adm, body, marker, receipt, sent, digest, cur, att, rd>>

\* ---- Hermes ------------------------------------------------------------------
Restart ==
  /\ up /\ restarts < MaxRestarts
  /\ up' = FALSE /\ restarts' = restarts + 1
  /\ adm' = [i \in Ids |-> IF adm[i] = "running" THEN "unknown" ELSE adm[i]]
  /\ UNCHANGED <<lostResp, body, marker, receipt, claim, sent, digest, lostReport, ph, cur, att, rd>>

Start ==
  /\ ~up /\ up' = TRUE
  /\ UNCHANGED <<restarts, lostResp, adm, body, marker, receipt, claim, sent, digest, lostReport, ph, cur, att, rd>>

WriteMarker(i) ==
  /\ up /\ adm[i] = "running" /\ ~marker[i]
  /\ marker' = [marker EXCEPT ![i] = TRUE]
  /\ UNCHANGED <<up, restarts, lostResp, adm, body, receipt, claim, sent, digest, lostReport, ph, cur, att, rd>>

Reply(i) ==
  /\ up /\ adm[i] = "running" /\ marker[i]
  /\ adm' = [adm EXCEPT ![i] = "done"]
  /\ IF claim[i]
       THEN /\ receipt' = [receipt EXCEPT ![i] = "held"] /\ UNCHANGED sent
       ELSE /\ receipt' = [receipt EXCEPT ![i] = "sent"] /\ sent' = sent + 1
  /\ UNCHANGED <<up, restarts, lostResp, body, marker, claim, digest, lostReport, ph, cur, att, rd>>

Dispatcher == SendNew \/ SendAgain \/ GotSent \/ ToDigest \/ Timeout \/ Redeliver \/ GiveUp
Hermes == Start \/ \E i \in Ids : WriteMarker(i) \/ Reply(i)

Next == Dispatcher \/ Hermes \/ Restart

Spec == Init /\ [][Next]_vars
        /\ WF_vars(Dispatcher) /\ WF_vars(Start)
        /\ \A i \in Ids : WF_vars(WriteMarker(i)) /\ WF_vars(Reply(i))

\* ---- properties ----------------------------------------------------------------
Delivered == sent + digest

\* N1: the notification reaches the Owner at most once (reply or digest).
NoDoubleDelivery == Delivered <= 1

\* N2: a finished notification was delivered or its loss was reported.
NoSilentLoss == ph \in Terminal => (Delivered >= 1 \/ lostReport >= 1)

\* N3: a loss report is never sent for a delivered notification, and nothing is
\* delivered after the report.
ReportOnlyIfUndelivered == lostReport >= 1 => Delivered = 0

\* N4: one Hermes restart (and one lost response) never loses the notification.
DeliveredDespiteOneRestart == [](restarts <= 1) => <>(Delivered >= 1)

\* N5: every behaviour settles.
EventuallySettled == <>(ph \in Terminal)
=============================================================================
