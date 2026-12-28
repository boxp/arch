--------------------------- MODULE KohakoCuiSend ---------------------------
(***************************************************************************)
(* BOXP-1406: 端末版コハコ (kohako-cui) が発言 1 件を家の BFF へ送る流れ。 *)
(* 仕様の正本: vault Projects/is01/kohako-cui-spec.md「送信の決まり」      *)
(*                                                                         *)
(* CUI は受付番号・本文・期限を変えずに送り直し、「届いていない」と確かめ  *)
(* られた時だけ下書きに戻す。戻した下書きは次に新しい番号で送られるので、  *)
(* 戻した後に元の発言が受け付けられると二重送信になる。                    *)
(*                                                                         *)
(* BFF 側は POST messages の順序だけを写す:                                *)
(*   期限切れ → 410。受付済みの番号 → 202（新しい run は作らない）。       *)
(*   ほかの依頼が進行中 → 429（記録しない）。それ以外 → 受け付けて 202。   *)
(* 要求は CUI が待つのをやめた後にも遅れて届く (stale)。                   *)
(*                                                                         *)
(* 省くもの: 期限の実時間、CUI の終了、BFF が保存前に落ちて受付を忘れる場 *)
(* 合、受付から 24 時間後の削除、返事を待つ間の停止・承認。                *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS
    MaxFaults,       \* 通信断・時間切れの回数の上限（有限にするため）
    MaxFlips,        \* ほかの端末の依頼・ログイン切れの切り替わりの上限（同上）
    NewIdOnRetry,    \* 壊した版: 送り直しで受付番号を変える
    ReturnOn429,     \* 壊した版: 不明な送信の後でも 429 なら下書きに戻す
    ReturnOn404      \* 壊した版: 期限前の照会 404 で下書きに戻す

VARIABLES
    phase,     \* "posting" | "waiting" | "login" | "probing" | "tracking" | "returned"
    uncertain, \* 結果が分からない送信が一度でもあったか
    stale,     \* CUI が待つのをやめ、まだ BFF に届いていない POST の数
    runs,      \* BFF がこの発言で始めた run の数
    accepted,  \* 今の受付番号が受け付けられているか
    expired, busy, loggedIn, faults, flips

vars == <<phase, uncertain, stale, runs, accepted, expired, busy, loggedIn, faults, flips>>
env  == <<expired, busy, loggedIn, flips>>

TypeOK ==
    /\ phase \in {"posting", "waiting", "login", "probing", "tracking", "returned"}
    /\ uncertain \in BOOLEAN /\ stale \in 0..MaxFaults
    /\ runs \in 0..(MaxFaults + 2) /\ accepted \in BOOLEAN

Init ==
    /\ phase = "posting" /\ uncertain = FALSE /\ stale = 0
    /\ runs = 0 /\ accepted = FALSE /\ expired = FALSE /\ busy \in BOOLEAN
    /\ loggedIn \in BOOLEAN /\ faults = 0 /\ flips = 0

----------------------------------------------------------------------------
\* まわり

Expire == ~expired /\ expired' = TRUE
          /\ UNCHANGED <<phase, uncertain, stale, runs, accepted, busy, loggedIn, faults, flips>>

FlipBusy == flips < MaxFlips /\ busy' = ~busy /\ flips' = flips + 1
            /\ UNCHANGED <<phase, uncertain, stale, runs, accepted, expired, loggedIn, faults>>

LoginExpires == flips < MaxFlips /\ loggedIn /\ loggedIn' = FALSE /\ flips' = flips + 1
                /\ UNCHANGED <<phase, uncertain, stale, runs, accepted, expired, busy, faults>>

\* 遅れた POST が BFF に届く。応答を待つ者はいない。ログインは入口で確かめるので、通った後の要求として扱う。
StaleArrives ==
    /\ stale > 0 /\ stale' = stale - 1
    /\ IF ~expired /\ ~accepted /\ ~busy
         THEN accepted' = TRUE /\ runs' = runs + 1
         ELSE UNCHANGED <<accepted, runs>>
    /\ UNCHANGED <<phase, uncertain, faults>> /\ UNCHANGED env

StaleLost == stale > 0 /\ stale' = stale - 1
             /\ UNCHANGED <<phase, uncertain, runs, accepted, faults>> /\ UNCHANGED env

----------------------------------------------------------------------------
\* CUI の POST

\* 応答が来ない。要求は消えたか、後から届く (stale) か、処理されて応答だけ失われたか。
PostTimesOut ==
    /\ phase = "posting" /\ faults < MaxFaults /\ faults' = faults + 1
    /\ phase' = "waiting" /\ uncertain' = TRUE
    /\ \/ stale' = stale + 1 /\ UNCHANGED <<runs, accepted>>
       \/ UNCHANGED <<stale, runs, accepted>>
       \/ /\ ~expired /\ ~accepted /\ ~busy /\ loggedIn
          /\ accepted' = TRUE /\ runs' = runs + 1 /\ UNCHANGED stale
    /\ UNCHANGED env

PostAnswered ==
    /\ phase = "posting"
    /\ UNCHANGED <<stale, faults>> /\ UNCHANGED env
    /\ CASE ~loggedIn -> phase' = "login" /\ UNCHANGED <<uncertain, runs, accepted>>
         [] loggedIn /\ expired -> phase' = "probing" /\ UNCHANGED <<uncertain, runs, accepted>>
         [] loggedIn /\ ~expired /\ accepted -> phase' = "tracking" /\ UNCHANGED <<uncertain, runs, accepted>>
         [] loggedIn /\ ~expired /\ ~accepted /\ busy ->
              /\ phase' = IF uncertain /\ ~ReturnOn429 THEN "waiting" ELSE "returned"
              /\ UNCHANGED <<uncertain, runs, accepted>>
         [] OTHER -> phase' = "tracking" /\ accepted' = TRUE /\ runs' = runs + 1 /\ UNCHANGED uncertain

\* 待ち時間が過ぎた → 同じ番号・本文・期限で送り直す。
Resend ==
    /\ phase = "waiting"
    /\ phase' = IF ReturnOn404 THEN "probing" ELSE "posting"
    /\ accepted' = IF NewIdOnRetry THEN FALSE ELSE accepted
    /\ UNCHANGED <<uncertain, stale, runs, faults>> /\ UNCHANGED env

LogIn == phase = "login" /\ loggedIn' = TRUE /\ phase' = "posting"
         /\ UNCHANGED <<uncertain, stale, runs, accepted, expired, busy, faults, flips>>

\* 期限切れの後に番号で照会する。200 → 受付済み、404 → 届いていない。
Probe ==
    /\ phase = "probing" /\ phase' = IF accepted THEN "tracking" ELSE "returned"
    /\ UNCHANGED <<uncertain, stale, runs, accepted, faults>> /\ UNCHANGED env

Next == Expire \/ FlipBusy \/ LoginExpires \/ StaleArrives \/ StaleLost
        \/ PostTimesOut \/ PostAnswered \/ Resend \/ LogIn \/ Probe

Spec == Init /\ [][Next]_vars
        /\ WF_vars(Expire) /\ WF_vars(PostAnswered) /\ WF_vars(Resend) /\ WF_vars(LogIn) /\ WF_vars(Probe)

----------------------------------------------------------------------------
\* 性質

\* 1 つの発言から run は 1 つまで。
AtMostOneRun == runs <= 1

\* 「届いていない」と言って下書きに戻した後は、受け付けられておらず、これから受け付けられることもない。
ReturnedIsTrue == phase = "returned" => runs = 0 /\ (stale = 0 \/ expired)

\* 「返事を待っています」は受け付けられた時だけ。
TrackedIsAccepted == phase = "tracking" => runs >= 1

\* 通信断が続かなければ、必ず「返事待ち」か「下書きに戻した」に落ち着く。
Settles == <>(phase \in {"tracking", "returned"})

\* 到達の確認（違反 = その状況が起きうる）。
NeverRecovered == ~(uncertain /\ phase = "tracking")
NeverReturnedAfterDoubt == ~(uncertain /\ phase = "returned")
=============================================================================
