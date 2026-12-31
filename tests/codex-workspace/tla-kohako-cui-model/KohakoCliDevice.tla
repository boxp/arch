-------------------------- MODULE KohakoCliDevice --------------------------
(***************************************************************************)
(* BOXP-1557: kohako CLI の「登録した端末」の登録・使用・失効。            *)
(* 仕様: vault Projects/is01/kohako-cui-trusted-device.md                  *)
(*                                                                         *)
(* 家は 1 つの要求を 2 段で扱う。Arrive（署名・時刻・番号・登録を確かめ    *)
(* る）と、少し後の Submit（会話へ入れる直前に登録だけをもう一度見る）。   *)
(* 会話へ入れた発言は、さらに後の Begin でコハコ（Hermes）に渡る。         *)
(* 失効は、メモリで断る (blocked) → 保存 (stopping) → その端末から始まった *)
(* 発言を渡さないようにし、続いている返事に止める頼みを出して (halting)     *)
(* 「失効しました」(acked) の順。頼みは届かないことがあり、止まるまで出し  *)
(* 直す。家はいつでも落ちて、保存した登録簿だけから起き直し、登録の無い    *)
(* 端末の返事が続いていれば止める頼みを出す。                              *)
(*                                                                         *)
(* 省くもの: 署名の計算、時刻のずれの幅（再起動より前に署名した要求を断る  *)
(* ことだけを boot の回数で表す）、入口（Cloudflare Access）の中身、台数の *)
(* 上限、返事がひとりでに終わること（続いている間だけが問題になる）、渡し  *)
(* た応答が途中で切れて、動き出したか分からない発言、本人が家の画面から    *)
(* やり直した発言（失効では止めない）、端末の側で登録                      *)
(* を消す操作（家の側の順序は失効と同じ）、CLI の画面（登録を失う前に聞い  *)
(* た答えが後から届く順序は試験で見る）、失効・取り消しの後に遅れて届いた  *)
(* 登録の要求（家は新しい番号で登録するので、端末の持つ番号は生き返らない。*)
(* 誰も鍵を持たない登録が一覧に 1 つ残り、失効で消せる）。                 *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    MaxCopies,     \* 発言の要求が家へ届く回数（写しの送り直しを含む）の上限
    MaxFaults,     \* 応答の喪失・保存の失敗・入口での拒否の回数の上限
    NoRecheck,     \* 壊した版: 会話へ入れる直前に登録を見直さない
    StaleWrites,   \* 壊した版: 「最後に使った時刻」の保存が、始めた時の控えを後から書く
    NoBootRule,    \* 壊した版: 再起動より前に署名した要求を断らない
    AckUnsaved,    \* 壊した版: 保存に失敗しても「失効しました」と答える
    NewKeyOnRetry, \* 壊した版: 登録の応答が無い時、鍵を作り直して送り直す
    EraseOnEdge,   \* 壊した版: 入口での拒否でも鍵のファイルを消す
    RenewRevives,  \* 壊した版: 延長の要求が来た時に、失効した鍵でも登録する
    ForgetOrigin,  \* 壊した版: 再起動すると、返事がどの端末から始まったかを忘れる
    NoSweep,       \* 壊した版: 起動した時に、登録の無い端末の返事を見直さない
    BeginsStopped, \* 壊した版: 止めた時にまだ渡していなかった発言を、後から渡す
    StopOnce       \* 壊した版: 止める頼みが届かなくても、頼み直さない

Other == 0         \* 先に登録してある別の端末。失効しない
Keys == 1..2       \* この端末が作る鍵（登録のたびに新しい番号）
Ids == 1..2        \* 署名した発言の「1 回限りの番号」

VARIABLES
    cli,           \* "qr" | "asking" | "writing" | "undo" | "in"
    memKey, file,  \* 登録の途中にメモリで持つ鍵、鍵のファイルの中身（0 は無し）
    nextKey,
    asks, answered,\* 家へ向かう登録の要求、「登録した」の応答（鍵の集合）
    reqs, copies,  \* 番号 -> [key, boot]（key 0 は未使用）
    mem, disk,     \* 家のメモリの登録簿（"none" "active" "blocked"）と、保存した登録簿
    revoking,      \* 失効の保存待ち
    stopping,      \* 失効を保存できて、返事を止める前
    waiting,       \* 会話に入ったが、まだコハコに渡していない発言
    replies,       \* 続いている返事（それを始めた発言の番号）
    halting,       \* そのうち、止める頼みを出している物
    unknown,       \* ForgetOrigin の時だけ: どの端末から始まったか分からなくなった返事
    renew,         \* 期限を延ばす要求（0 はまだ、鍵の番号は家へ向かう途中、3 は済み）
    snaps,         \* StaleWrites の時だけ: 書きかけの控え
    seen, handling, boot,
    acked, expired, runs, late, everBlocked, faults, crashed, undoLost

cliVars == <<cli, memKey, file, nextKey, crashed, undoLost>>
netVars == <<asks, answered, reqs, copies>>
talkVars == <<stopping, waiting, replies, halting, unknown, renew>>
regVars == <<mem, disk, revoking, snaps, seen, handling, boot, acked, expired, runs, late, everBlocked>>
homeVars == <<regVars, talkVars>>
vars == <<cliVars, netVars, homeVars, faults>>

Active(k) == mem[k] = "active" /\ k \notin expired
Saved(m) == {k \in DOMAIN m : m[k] = "active"}

TypeOK ==
    /\ cli \in {"qr", "asking", "writing", "undo", "in"}
    /\ memKey \in {0} \cup Keys /\ file \in {0} \cup Keys /\ nextKey \in 1..3
    /\ mem \in [{Other} \cup Keys -> {"none", "active", "blocked"}]
    /\ disk \subseteq ({Other} \cup Keys)
    /\ copies \in 0..MaxCopies /\ faults \in 0..MaxFaults /\ boot \in 0..1
    /\ stopping \subseteq Keys /\ waiting \subseteq Ids /\ replies \subseteq Ids /\ halting \subseteq replies /\ unknown \subseteq Ids /\ renew \in 0..3

Init ==
    /\ cli = "qr" /\ memKey = 0 /\ file = 0 /\ nextKey = 1 /\ crashed = FALSE /\ undoLost = FALSE
    /\ asks = {} /\ answered = {} /\ copies = MaxCopies
    /\ reqs = [i \in Ids |-> [key |-> 0, boot |-> 0]]
    /\ mem = [k \in {Other} \cup Keys |-> IF k = Other THEN "active" ELSE "none"]
    /\ disk = {Other} /\ revoking = {} /\ snaps = {} /\ seen = {} /\ handling = {} /\ boot = 0
    /\ acked = {} /\ expired = {} /\ runs = [i \in Ids |-> 0] /\ late = FALSE /\ everBlocked = {}
    /\ faults = 0 /\ stopping = {} /\ waiting = {} /\ replies = {} /\ halting = {} /\ unknown = {} /\ renew = 0

Fault == faults < MaxFaults /\ faults' = faults + 1

----------------------------------------------------------------------------
\* 端末: 登録

Ask ==
    /\ cli = "qr" /\ nextKey \in Keys
    /\ cli' = "asking" /\ memKey' = nextKey /\ nextKey' = nextKey + 1 /\ asks' = asks \cup {nextKey}
    /\ UNCHANGED <<file, crashed, undoLost, answered, reqs, copies, homeVars, faults>>

\* 応答が来ない。同じ鍵で送り直す。
AskAgain ==
    /\ cli = "asking" /\ Fault
    /\ LET k == IF NewKeyOnRetry /\ nextKey \in Keys THEN nextKey ELSE memKey IN
         /\ memKey' = k /\ asks' = asks \cup {k}
         /\ nextKey' = IF k = nextKey THEN nextKey + 1 ELSE nextKey
    /\ UNCHANGED <<cli, file, crashed, undoLost, answered, reqs, copies, homeVars>>

GotAnswer ==
    /\ cli = "asking" /\ memKey \in answered /\ cli' = "writing"
    /\ UNCHANGED <<memKey, file, nextKey, crashed, undoLost, netVars, homeVars, faults>>

WriteFile ==
    /\ cli = "writing" /\ cli' = "in" /\ file' = memKey /\ memKey' = 0
    /\ UNCHANGED <<nextKey, crashed, undoLost, netVars, homeVars, faults>>

WriteFails ==
    /\ cli = "writing" /\ Fault /\ cli' = "undo"
    /\ UNCHANGED <<memKey, file, nextKey, crashed, undoLost, netVars, homeVars>>

\* 書けなかったので、家の登録を取り消す。届かなければ、家の画面での失効を案内する。
Undo ==
    /\ cli = "undo" /\ cli' = "qr" /\ memKey' = 0
    /\ \/ /\ mem' = [mem EXCEPT ![memKey] = "none"] /\ disk' = disk \ {memKey}
          /\ acked' = acked \cup {memKey} /\ UNCHANGED <<undoLost, faults>>
       \/ Fault /\ undoLost' = TRUE /\ UNCHANGED <<mem, disk, acked>>
    /\ UNCHANGED <<file, nextKey, crashed, netVars, revoking, snaps, seen, handling, boot, expired, runs, late, everBlocked, talkVars>>

\* CLI が落ちる。メモリの鍵は消え、開き直すとファイルだけが残っている。
Crash ==
    /\ ~crashed /\ crashed' = TRUE /\ memKey' = 0 /\ cli' = IF file = 0 THEN "qr" ELSE "in"
    /\ UNCHANGED <<file, nextKey, undoLost, netVars, homeVars, faults>>

----------------------------------------------------------------------------
\* 端末: 使用

Send(i) ==
    /\ cli = "in" /\ reqs[i].key = 0 /\ reqs' = [reqs EXCEPT ![i] = [key |-> file, boot |-> boot]]
    /\ UNCHANGED <<cliVars, asks, answered, copies, homeVars, faults>>

\* 会話を読む要求。登録が無いと家が答えた時だけ、鍵を消して QR に戻る。
Poll ==
    /\ cli = "in" /\ ~Active(file) /\ file' = 0 /\ cli' = "qr"
    /\ UNCHANGED <<memKey, nextKey, crashed, undoLost, netVars, homeVars, faults>>

\* 家に届く前に、入口で断られた。
PollEdge ==
    /\ cli = "in" /\ Fault
    /\ IF EraseOnEdge THEN file' = 0 /\ cli' = "qr" ELSE UNCHANGED <<file, cli>>
    /\ UNCHANGED <<memKey, nextKey, crashed, undoLost, netVars, homeVars>>

\* 期限を延ばす（QR のログインが通っている間）。要求が届くまでの間も、失効は別に進む。
AskRenew ==
    /\ cli = "in" /\ renew = 0 /\ renew' = file
    /\ UNCHANGED <<cliVars, netVars, regVars, stopping, waiting, replies, halting, unknown, faults>>

----------------------------------------------------------------------------
\* 家

\* 登録。保存してからメモリに入れて答える。同じ鍵なら何度でも同じ答え。
Register(k) ==
    /\ k \in asks /\ mem[k] # "blocked" /\ k \notin acked \cup expired \cup stopping
    /\ mem' = [mem EXCEPT ![k] = "active"] /\ disk' = Saved(mem) \cup {k}
    /\ asks' = asks \ {k}
    /\ \/ answered' = answered \cup {k} /\ UNCHANGED faults
       \/ Fault /\ UNCHANGED answered
    /\ UNCHANGED <<cliVars, reqs, copies, revoking, snaps, seen, handling, boot, acked, expired, runs, late, everBlocked, talkVars>>

\* 延長の要求が届く。登録が生きていれば期限が延びるだけ（Expire が後になる）。生きていなければ断り、端末は鍵を作り直す。
RenewLands ==
    /\ renew \in Keys /\ renew' = 3
    /\ IF RenewRevives /\ ~Active(renew)
         THEN mem' = [mem EXCEPT ![renew] = "active"] /\ disk' = disk \cup {renew}
         ELSE UNCHANGED <<mem, disk>>
    /\ UNCHANGED <<cliVars, netVars, revoking, snaps, seen, handling, boot, acked, expired, runs, late, everBlocked, stopping, waiting, replies, halting, unknown, faults>>

\* 発言が届く。送った本人からでも、写しの送り直しでも同じ。
Arrive(i) ==
    /\ reqs[i].key # 0 /\ copies > 0 /\ copies' = copies - 1
    /\ IF Active(reqs[i].key) /\ i \notin seen /\ (NoBootRule \/ reqs[i].boot = boot)
         THEN handling' = handling \cup {i} /\ seen' = seen \cup {i}
         ELSE UNCHANGED <<handling, seen>>
    /\ UNCHANGED <<cliVars, asks, answered, reqs, mem, disk, revoking, snaps, boot, acked, expired, runs, late, everBlocked, talkVars, faults>>

Submit(i) ==
    /\ i \in handling /\ handling' = handling \ {i}
    /\ LET k == reqs[i].key IN
         IF NoRecheck \/ Active(k)
           THEN runs' = [runs EXCEPT ![i] = @ + 1] /\ late' = (late \/ k \in acked \cup expired) /\ waiting' = waiting \cup {i}
           ELSE UNCHANGED <<runs, late, waiting>>
    /\ UNCHANGED <<cliVars, netVars, mem, disk, revoking, snaps, seen, boot, acked, expired, everBlocked, stopping, replies, halting, unknown, renew, faults>>

\* 前の返事や Hermes の用意を待った後で、コハコに渡す。
Begin(i) ==
    /\ i \in waiting /\ waiting' = waiting \ {i} /\ replies' = replies \cup {i}
    /\ UNCHANGED <<cliVars, netVars, regVars, stopping, halting, unknown, renew, faults>>

Revoke(k) ==
    /\ mem[k] # "none" /\ k \notin revoking /\ k \notin expired
    /\ mem' = [mem EXCEPT ![k] = "blocked"] /\ revoking' = revoking \cup {k} /\ everBlocked' = everBlocked \cup {k}
    /\ UNCHANGED <<cliVars, netVars, disk, snaps, seen, handling, boot, acked, expired, runs, late, talkVars, faults>>

\* 保存は 1 本の列で、書く時の登録簿を書く。前に保存できず断り続けている端末は、書かれないが一覧には残る。
Save ==
    /\ revoking # {} /\ disk' = Saved(mem) /\ stopping' = stopping \cup revoking /\ revoking' = {}
    /\ mem' = [k \in DOMAIN mem |-> IF k \in revoking THEN "none" ELSE mem[k]]
    /\ UNCHANGED <<cliVars, netVars, snaps, seen, handling, boot, acked, expired, runs, late, everBlocked, waiting, replies, halting, unknown, renew, faults>>

\* 保存できたら、渡す前の発言は渡さずに終え、続いている返事に止める頼みを出して「失効しました」と答える。
StopAndAck ==
    /\ stopping # {} /\ stopping' = {} /\ acked' = acked \cup stopping
    /\ halting' = halting \cup {i \in replies : reqs[i].key \in stopping}
    /\ waiting' = {i \in waiting : BeginsStopped \/ reqs[i].key \notin stopping}
    /\ UNCHANGED <<cliVars, netVars, mem, disk, revoking, snaps, seen, handling, boot, expired, runs, late, everBlocked, replies, unknown, renew, faults>>

\* 止める頼みが届く。届かなければ、止まるまで頼み直す。
Halt(i) ==
    /\ i \in halting
    /\ \/ halting' = halting \ {i} /\ replies' = replies \ {i} /\ UNCHANGED faults
       \/ Fault /\ halting' = (IF StopOnce THEN halting \ {i} ELSE halting) /\ UNCHANGED replies
    /\ UNCHANGED <<cliVars, netVars, regVars, stopping, waiting, unknown, renew>>

\* 保存に失敗。「失効しました」とは答えない。メモリでは断り続け、一覧には残るので押し直せる。
SaveFails ==
    /\ revoking # {} /\ Fault /\ revoking' = {}
    /\ acked' = IF AckUnsaved THEN acked \cup revoking ELSE acked
    /\ UNCHANGED <<cliVars, netVars, mem, disk, snaps, seen, handling, boot, expired, runs, late, everBlocked, talkVars>>

\* 「最後に使った時刻」の保存。
Touch ==
    /\ \E k \in Keys : Active(k)
    /\ IF StaleWrites THEN snaps' = snaps \cup {Saved(mem)} /\ UNCHANGED disk
                      ELSE disk' = Saved(mem) /\ UNCHANGED snaps
    /\ UNCHANGED <<cliVars, netVars, mem, revoking, seen, handling, boot, acked, expired, runs, late, everBlocked, talkVars, faults>>
TouchLands(s) ==
    /\ s \in snaps /\ snaps' = snaps \ {s} /\ disk' = s
    /\ UNCHANGED <<cliVars, netVars, mem, revoking, seen, handling, boot, acked, expired, runs, late, everBlocked, talkVars, faults>>

Expire(k) ==
    /\ mem[k] = "active" /\ k \notin expired /\ expired' = expired \cup {k}
    /\ UNCHANGED <<cliVars, netVars, mem, disk, revoking, snaps, seen, handling, boot, acked, runs, late, everBlocked, talkVars, faults>>

Restart ==
    /\ boot = 0 /\ boot' = 1 /\ seen' = {} /\ handling' = {} /\ revoking' = {} /\ snaps' = {}
    /\ mem' = [k \in DOMAIN mem |-> IF k \in disk THEN "active" ELSE "none"]
    /\ stopping' = {} /\ waiting' = {} \* 渡したか分からない発言は、起き直した後に渡さない（BOXP-811）
    /\ IF ForgetOrigin
         THEN unknown' = replies /\ replies' = {} /\ halting' = {}
         ELSE halting' = {i \in replies : ~NoSweep /\ reqs[i].key \notin disk} /\ UNCHANGED <<replies, unknown>>
    /\ UNCHANGED <<cliVars, netVars, disk, acked, expired, runs, late, everBlocked, renew, faults>>

Next ==
    \/ Ask \/ AskAgain \/ GotAnswer \/ WriteFile \/ WriteFails \/ Undo \/ Crash
    \/ Poll \/ PollEdge \/ AskRenew \/ RenewLands \/ Save \/ StopAndAck \/ SaveFails \/ Touch \/ Restart
    \/ \E i \in Ids : Send(i) \/ Arrive(i) \/ Submit(i) \/ Begin(i) \/ Halt(i)
    \/ \E k \in Keys : Register(k) \/ Revoke(k) \/ Expire(k)
    \/ \E s \in snaps : TouchLands(s)

Spec == Init /\ [][Next]_vars /\ WF_vars(Poll) /\ \A i \in Ids : WF_vars(Halt(i))

----------------------------------------------------------------------------
\* 性質

\* 「失効しました」の後と期限の後に、会話へ入る発言は無い。
NoneAfterRevoke == ~late

\* 失効した端末は、家を再起動しても戻らない。
NoRevival == \A k \in acked : mem[k] # "active" /\ k \notin disk

\* ほかの端末の登録は変わらない。
OthersKept == mem[Other] = "active" /\ Other \in disk

\* 署名した発言 1 つが会話に入るのは 1 回まで（家の再起動をまたいだ送り直しを含む）。
NoReplay == \A i \in Ids : runs[i] <= 1

\* 登録が消えた端末から始まった返事が続いているのは、止める直前か、止める頼みを出している間だけ（家がどこで落ちても）。
\* 受け付けただけの発言が、後から新しく始まることも無い。
RepliesStop == \A i \in replies \cup unknown : mem[reqs[i].key] # "none" \/ reqs[i].key \in stopping \/ i \in halting

\* 誰も鍵を持たない登録が残るのは、CLI が落ちた・取り消しが届かない・「失効しました」の前に家が落ちた時だけ。
\* 最後の場合は一覧に残っているので、もう一度失効する。
Kept == {memKey, file}
NoOrphan == ~crashed /\ ~undoLost => \A k \in Keys \ everBlocked : Active(k) => k \in Kept

\* 上の 6 つをまとめて調べる。
Safety == NoneAfterRevoke /\ NoRevival /\ OthersKept /\ NoReplay /\ RepliesStop /\ NoOrphan

\* 使える登録の鍵を、CLI が消すことは無い。
NoNeedlessErase == [][file # 0 /\ file' = 0 => ~Active(file)]_vars

\* 失効・期限切れの鍵は、いつか消える（QR に戻る）。止める頼みを出した返事は、いつか止まる。
Settles ==
    /\ \A k \in Keys : (file = k /\ k \in acked \cup expired) ~> (file # k)
    /\ \A i \in Ids : i \in halting ~> i \notin replies

\* 到達の確認（違反 = その状況が起きうる）。
NeverRefusedLate == \A i \in handling : Active(reqs[i].key)
NeverLeftover == \A k \in Keys : Active(k) => k \in Kept
NeverUnsavedReturns == \A k \in everBlocked : mem[k] # "active"
NeverRenewsGone == renew \in Keys => Active(renew)
NeverStoppedReply == boot = 0 => \A i \in Ids : runs[i] > 0 => i \in waiting \cup replies
NeverOutlives == \A i \in halting : reqs[i].key \notin acked
=============================================================================
