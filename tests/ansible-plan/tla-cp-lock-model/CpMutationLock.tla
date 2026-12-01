---------------------------- MODULE CpMutationLock ----------------------------
(* BOXP-855: CP の Plan lock を Plan run と Apply/Upgrade の job で取り合う順序のモデル。
   仕様: Obsidian Projects/arch-ansible-plan/spec.md §5.1 / §5.5。
   - Plan run は CP ごとに lock を取り (取った後 CP 上の残りモジュールが無くなるのを待つ)、
     モジュールを流し、終わったら外す。degrade で止まる・lock を失う・lock 待ちを諦めることがある。
     run は何度でも来る (Restart)。
   - Apply (Upgrade も同じ) は CP を 1..N の順に全部 lock してから適用し、最後に全部外す。
     45分の待ち上限は「いつでも起きうる失敗」(ApplyFail、公平性なし) に置き換える。
   - RecheckAfterLock: Plan は lock を取った直後にもう一度 Apply の run を確かめ、見えていれば外す
     (取得と確認の間に Apply が見え始めても、Apply はその lock を待つので重ならない。ここでは1手にまとめる)。
   - Yield: Apply の run が見えている間、Plan は新しく lock を取りに行かず、lock 待ちは取りやめる
     (lock を持つ実行中・停止中の Plan は止めない)。
   - Hold: 旧挙動。Apply の run が見えている間、Plan を新しく始めず、止めた Plan を再開しない。
   時間・GitHub API の遅延・SSH の不達は入れていない。Apply の run が見える/見えないは即時。 *)
EXTENDS Naturals

CONSTANTS N, Plans, Yield, Hold, IdleWait, ApplyLockLoss, ApplyTimeout, RecheckAfterLock

None == "none"
A == "apply"
CPs == 1..N

VARIABLES lock, remote, ps, as, anext
vars == <<lock, remote, ps, as, anext>>

TypeOK ==
  /\ lock \in [CPs -> Plans \cup {None, A}]
  /\ remote \in [CPs -> Plans \cup {None}]
  /\ ps \in [Plans -> [CPs -> {"pending", "locking", "running", "stopped", "done"}]]
  /\ as \in {"idle", "waiting", "applying", "done", "failed"}
  /\ anext \in 1..(N + 1)

Init ==
  /\ lock = [c \in CPs |-> None]
  /\ remote = [c \in CPs |-> None]
  /\ ps = [p \in Plans |-> [c \in CPs |-> "pending"]]
  /\ as = "idle"
  /\ anext = 1

ApplyVisible == as \in {"waiting", "applying"}
SetPs(p, c, s) == ps' = [ps EXCEPT ![p][c] = s]
Free(c) == lock[c] = None /\ (IdleWait => remote[c] = None)

\* ---- Plan run p, CP c ----
PlanBeginLock(p, c) ==
  /\ ps[p][c] = "pending"
  /\ (Yield \/ Hold) => ~ApplyVisible
  /\ SetPs(p, c, "locking")
  /\ UNCHANGED <<lock, remote, as, anext>>

PlanAcquire(p, c) == \* RecheckAfterLock: lock を取った直後に Apply の run を確かめ、見えていれば外して未開始に戻す
  /\ ps[p][c] = "locking"
  /\ Free(c)
  /\ (Yield /\ RecheckAfterLock) => ~ApplyVisible
  /\ lock' = [lock EXCEPT ![c] = p]
  /\ SetPs(p, c, "running")
  /\ UNCHANGED <<remote, as, anext>>

PlanCancelLock(p, c) == \* yield/hold で lock 待ちを取りやめる
  /\ ps[p][c] = "locking"
  /\ (Yield \/ Hold) /\ ApplyVisible
  /\ SetPs(p, c, "pending")
  /\ UNCHANGED <<lock, remote, as, anext>>

PlanLockTimeout(p, c) == \* lock 待ち超え → skip
  /\ ps[p][c] = "locking"
  /\ SetPs(p, c, "done")
  /\ UNCHANGED <<lock, remote, as, anext>>

PlanModule(p, c) == \* runner が CP 上で1 task を始める
  /\ ps[p][c] = "running" /\ lock[c] = p /\ remote[c] = None
  /\ remote' = [remote EXCEPT ![c] = p]
  /\ UNCHANGED <<lock, ps, as, anext>>

ModuleEnd(c) == \* CP 上のモジュールは runner が止まっても終わるまで続き、いずれ終わる
  /\ remote[c] \in Plans
  /\ remote' = [remote EXCEPT ![c] = None]
  /\ UNCHANGED <<lock, ps, as, anext>>

PlanStop(p, c) == \* degrade / hold の SIGSTOP (runner 側だけ)
  /\ ps[p][c] = "running"
  /\ SetPs(p, c, "stopped")
  /\ UNCHANGED <<lock, remote, as, anext>>

PlanResume(p, c) ==
  /\ ps[p][c] = "stopped"
  /\ Hold => ~ApplyVisible
  /\ SetPs(p, c, "running")
  /\ UNCHANGED <<lock, remote, as, anext>>

PlanFinish(p, c) ==
  /\ ps[p][c] = "running" /\ lock[c] = p /\ remote[c] # p
  /\ lock' = [lock EXCEPT ![c] = None]
  /\ SetPs(p, c, "done")
  /\ UNCHANGED <<remote, as, anext>>

PlanLockLost(p, c) == \* SSH 断・heartbeat 切れ。runner は止めて failure、CP 上のモジュールは残りうる
  /\ ps[p][c] \in {"running", "stopped"} /\ lock[c] = p
  /\ lock' = [lock EXCEPT ![c] = None]
  /\ SetPs(p, c, "done")
  /\ UNCHANGED <<remote, as, anext>>

PlanRestart(p) == \* 同じ PR (または別 PR) の次の Plan run
  /\ \A c \in CPs : ps[p][c] = "done"
  /\ ps' = [ps EXCEPT ![p] = [c \in CPs |-> "pending"]]
  /\ UNCHANGED <<lock, remote, as, anext>>

\* ---- Apply / Upgrade job ----
ReleaseA == [c \in CPs |-> IF lock[c] = A THEN None ELSE lock[c]]

ApplyStart ==
  /\ as \in {"idle", "done", "failed"}
  /\ as' = "waiting" /\ anext' = 1
  /\ UNCHANGED <<lock, remote, ps>>

ApplyAcquire ==
  /\ as = "waiting" /\ anext <= N
  /\ Free(anext)
  /\ lock' = [lock EXCEPT ![anext] = A]
  /\ anext' = anext + 1
  /\ UNCHANGED <<remote, ps, as>>

ApplyBegin ==
  /\ as = "waiting" /\ anext = N + 1
  /\ as' = "applying"
  /\ UNCHANGED <<lock, remote, ps, anext>>

ApplyFail == \* 合計の待ち上限超え。取った lock を外し、何も適用しない
  /\ ApplyTimeout /\ as = "waiting"
  /\ as' = "failed" /\ lock' = ReleaseA
  /\ UNCHANGED <<remote, ps, anext>>

ApplyLost(c) == \* 適用中に lock 保持の SSH が切れる
  /\ ApplyLockLoss /\ as = "applying" /\ lock[c] = A
  /\ lock' = [lock EXCEPT ![c] = None]
  /\ UNCHANGED <<remote, ps, as, anext>>

ApplyDone ==
  /\ as = "applying"
  /\ as' = "done" /\ lock' = ReleaseA
  /\ UNCHANGED <<remote, ps, anext>>

Next ==
  \/ \E p \in Plans, c \in CPs :
       \/ PlanBeginLock(p, c) \/ PlanAcquire(p, c) \/ PlanCancelLock(p, c) \/ PlanLockTimeout(p, c)
       \/ PlanModule(p, c) \/ PlanStop(p, c) \/ PlanResume(p, c) \/ PlanFinish(p, c) \/ PlanLockLost(p, c)
  \/ \E p \in Plans : PlanRestart(p)
  \/ \E c \in CPs : ModuleEnd(c) \/ ApplyLost(c)
  \/ ApplyStart \/ ApplyAcquire \/ ApplyBegin \/ ApplyFail \/ ApplyDone

\* 公平性: CP 上のモジュール・Plan の完了・再開・lock 待ちの取りやめは、できる状態が続けばいずれ起きる。
\* flock は順番を保証しないので、Apply の取得は弱公平 (取れる瞬間が来るたびに取れるとは限らない)。
Fairness ==
  /\ \A c \in CPs : WF_vars(ModuleEnd(c))
  /\ \A p \in Plans, c \in CPs :
       /\ SF_vars(PlanFinish(p, c)) /\ SF_vars(PlanResume(p, c)) /\ WF_vars(PlanCancelLock(p, c))
  /\ WF_vars(ApplyAcquire) /\ WF_vars(ApplyBegin) /\ WF_vars(ApplyDone)

Spec == Init /\ [][Next]_vars /\ Fairness

\* Apply の適用中は、どの CP でも Plan が lock を持たず、CP 上に Plan のモジュールも残っていない
NoOverlap ==
  as = "applying" =>
    \A c \in CPs : lock[c] \notin Plans /\ remote[c] = None /\ \A p \in Plans : ps[p][c] \notin {"running", "stopped"}

\* Apply が待ち始めたら、待ち上限の失敗に頼らずに適用まで進む (互いに待って止まらない・飢餓なし)。
\* 検査時は ApplyTimeout = FALSE (失敗で待ちを抜ける道を塞ぐ)
ApplyProgress == (as = "waiting") ~> (as = "applying")
================================================================================
