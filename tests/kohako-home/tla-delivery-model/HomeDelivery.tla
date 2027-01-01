--------------------------- MODULE HomeDelivery ---------------------------
(***************************************************************************)
(* BOXP-811: 家の発言 1 件を、BFF が Hermes の一時不通の間も持ち続け、     *)
(* 同じ発言ID（Idempotency-Key）で照合して届ける流れのモデル。            *)
(* 仕様の正本: vault Projects/kohako-home/delivery-recovery-spec.md       *)
(*                                                                         *)
(* Hermes 側は runs_idempotency の振る舞いだけを写す:                      *)
(*   受け取った key が未予約なら予約して run を 1 つ作る（同じ手の中で）。 *)
(*   予約済みなら新しい run は作らず元の run を返す。                      *)
(*   受付を断った時（停止中・拒否）は予約しない。                          *)
(* ネットワークは要求・応答の喪失と、BFF が諦めた後に要求が届く遅れを持つ。 *)
(*                                                                         *)
(* 省くもの: 承認・なでる・現場・通知返信、複数発言の並行、24 時間の経過、 *)
(* BFF 再起動、Hermes 再起動による run の中断、本文の違いによる 409。      *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    MaxPosts,        \* BFF が POST を出す回数の上限（状態を有限にするため）
    MaxManual,       \* 手動再試行の回数の上限（同上）
    MaxFlaps,        \* Hermes の停止・復帰の回数の上限（同上）
    NewKeyOnRetry,   \* 壊した版: 再試行で key を変える
    UnsentOnCancel   \* 壊した版: 送った可能性があっても取消を「未送信」と言う

VARIABLES
    up,        \* Hermes が受け付けられるか
    flaps,     \* 停止・復帰の回数
    reserved,  \* Hermes が予約した key（= 作った run）の集合
    completed, \* 終わった run の key の集合
    inflight,  \* ネットワーク上にある POST の key の集合（BFF が諦めた後も残りうる）
    ack,       \* BFF へ向かう 202 の key の集合
    phase,     \* BFF: "sending" | "posting" | "tracking" | "waiting" | "done" | "unsent" | "unknown"
    sent,      \* 一度でも POST を出したか（戻らない）
    key,       \* BFF がいま使う key
    track,     \* BFF が追っている run の key（0 = なし）
    reply,     \* 画面に出した返事の元の key（0 = なし）
    posts,     \* 出した POST の数
    manual,    \* 手動再試行の数
    lostAck    \* 予約後の 202 を失ったことがあるか（検査用）

vars == <<up, flaps, reserved, completed, inflight, ack, phase, sent, key, track, reply, posts, manual, lostAck>>

Keys == 1..(MaxPosts + 1)

TypeOK ==
    /\ up \in BOOLEAN
    /\ reserved \subseteq Keys /\ completed \subseteq reserved
    /\ inflight \subseteq Keys /\ ack \subseteq Keys
    /\ phase \in {"sending", "posting", "tracking", "waiting", "done", "unsent", "unknown"}
    /\ sent \in BOOLEAN /\ key \in Keys /\ track \in Keys \cup {0} /\ reply \in Keys \cup {0}

Init ==
    /\ up \in BOOLEAN /\ flaps = 0
    /\ reserved = {} /\ completed = {} /\ inflight = {} /\ ack = {}
    /\ phase = "sending" /\ sent = FALSE /\ key = 1 /\ track = 0 /\ reply = 0
    /\ posts = 0 /\ manual = 0 /\ lostAck = FALSE

----------------------------------------------------------------------------
\* Hermes とネットワーク

Flap ==
    /\ flaps < MaxFlaps
    /\ up' = ~up /\ flaps' = flaps + 1
    /\ UNCHANGED <<reserved, completed, inflight, ack, phase, sent, key, track, reply, posts, manual, lostAck>>

\* POST が Hermes に届き、受け付けられる。予約済みなら元の run を返すだけ。
Admit(k) ==
    /\ up /\ k \in inflight
    /\ reserved' = reserved \cup {k}
    /\ inflight' = inflight \ {k} /\ ack' = ack \cup {k}
    /\ UNCHANGED <<up, flaps, completed, phase, sent, key, track, reply, posts, manual, lostAck>>

\* POST が届かない・受付前に断られる（503・切断・拒否）。予約はしない。
DropRequest(k) ==
    /\ k \in inflight
    /\ inflight' = inflight \ {k}
    /\ UNCHANGED <<up, flaps, reserved, completed, ack, phase, sent, key, track, reply, posts, manual, lostAck>>

\* 予約後の 202 が BFF に届かない。
LoseAck(k) ==
    /\ k \in ack
    /\ ack' = ack \ {k} /\ lostAck' = TRUE
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, phase, sent, key, track, reply, posts, manual>>

RunCompletes(k) ==
    /\ up /\ k \in reserved \ completed
    /\ completed' = completed \cup {k}
    /\ UNCHANGED <<up, flaps, reserved, inflight, ack, phase, sent, key, track, reply, posts, manual, lostAck>>

----------------------------------------------------------------------------
\* BFF

\* 送る前の確認で Hermes に届かない → 未送信のまま待つ（reconnecting）。
PrecheckFails ==
    /\ phase = "sending" /\ ~up
    /\ phase' = "waiting"
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, track, reply, posts, manual, lostAck>>

\* POST を出す（確認の結果は 10 分残るので、Hermes が止まっていても出すことがある）。
Post ==
    /\ phase = "sending" /\ posts < MaxPosts
    /\ phase' = "posting" /\ sent' = TRUE /\ posts' = posts + 1
    /\ inflight' = inflight \cup {key}
    /\ UNCHANGED <<up, flaps, reserved, completed, ack, key, track, reply, manual, lostAck>>

\* 202 を受け取る。BFF はいまの key の 202 だけを自分の発言のものとして扱う。
GetAck ==
    /\ phase = "posting" /\ key \in ack
    /\ phase' = "tracking" /\ track' = key /\ ack' = ack \ {key}
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, sent, key, reply, posts, manual, lostAck>>

\* POST の timeout・5xx・切断（要求はまだネットワークに残っていてもよい）→ 受付確認中で待つ。
PostTimesOut ==
    /\ phase = "posting"
    /\ phase' = "waiting"
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, track, reply, posts, manual, lostAck>>

\* 照会で run の終わりを見る。返事は追っている run のものだけ。
SeeCompleted ==
    /\ phase = "tracking" /\ up /\ track \in completed
    /\ phase' = "done" /\ reply' = track
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, track, posts, manual, lostAck>>

\* 照会が続けて不通 → 受付確認中で待つ。
PollOutage ==
    /\ phase = "tracking" /\ ~up
    /\ phase' = "waiting" /\ track' = 0
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, reply, posts, manual, lostAck>>

\* 待ち時間が過ぎた・今すぐ再試行 → 同じ key で照合する。
Retry ==
    /\ phase = "waiting" /\ posts < MaxPosts
    /\ phase' = "sending"
    /\ key' = IF NewKeyOnRetry /\ key <= MaxPosts THEN key + 1 ELSE key
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, track, reply, posts, manual, lostAck>>

\* 取消・自動の期間切れ（待ち中か、POST を出す直前に確定する。出した後の取消は返事を止めるだけ）。
GiveUp ==
    /\ phase \in {"waiting", "sending"}
    /\ phase' = IF sent /\ ~UnsentOnCancel THEN "unknown" ELSE "unsent"
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, track, reply, posts, manual, lostAck>>

\* 手動再試行: 確定した依頼を同じ key でもう一度照合する。
ManualRetry ==
    /\ phase \in {"unsent", "unknown"} /\ manual < MaxManual
    /\ phase' = "waiting" /\ manual' = manual + 1
    /\ UNCHANGED <<up, flaps, reserved, completed, inflight, ack, sent, key, track, reply, posts, lostAck>>

Next ==
    \/ Flap
    \/ \E k \in Keys : Admit(k) \/ DropRequest(k) \/ LoseAck(k) \/ RunCompletes(k)
    \/ PrecheckFails \/ Post \/ GetAck \/ PostTimesOut \/ SeeCompleted \/ PollOutage
    \/ Retry \/ GiveUp \/ ManualRetry

Spec == Init /\ [][Next]_vars

----------------------------------------------------------------------------
\* 性質

\* 1 つの発言から Hermes の run は 1 つまで（二重実行しない）。
AtMostOneRun == Cardinality(reserved) <= 1

\* 「未送信」と言った時は、Hermes に run が無く、これから届く要求も無い。
UnsentIsTrue == phase = "unsent" => reserved = {} /\ inflight = {}

\* 画面の返事は Hermes で終わった run の結果だけ。
ReplyFromRun == reply # 0 => reply \in completed

\* 到達の確認（違反 = その状況が起きうる、を示すための性質）。
NeverDone == phase # "done"
NeverRecoveredAfterLostAck == ~(lostAck /\ phase = "done")
=============================================================================
