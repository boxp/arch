--------------------------- MODULE ReturnedResult ---------------------------
(***************************************************************************)
(* 結果を返し終えた run の反映の続き（BOXP-1553）。仕様の正本: vault       *)
(* Projects/task-board-assignment-integrity/spec.md の R1〜R5。            *)
(* 票 1 枚・結果 1 つ。runner は書込みの間のどこでも止まり、次の runner が *)
(* 続ける。本人は、いつでも helper（新しい rev）か手（rev はそのまま）で   *)
(* カードを動かし、TODO を足す。                                           *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS MaxCrash, MaxOwner,
          Resume,       \* R1・R2: 次の runner が反映を続ける
          Notify,       \* R4: 決められない保留を本人へ知らせる
          CommitFirst,  \* R3: 行き先を先に記録してから書く
          CheckRev      \* R1・T4: 本人の新しい rev を見たら書かない

VARIABLES
  pc,        \* "down" "look" "judge" "card" "ticket" "copies" "clear" "ai"
  crashes, owners,
  complete,  \* 最終出力が最後まで残っている
  blocked,   \* 結果が blocked（書く前の行き先を捨てて判定し直す）
  todo,      \* 未受領の必須 TODO
  recRun,    \* 開始記録
  target,    \* 記録した行き先の番号（0 = なし）
  mine,      \* 今の runner が書いている行き先の番号
  used,      \* 出した行き先の数
  cardRev, ticketRev,  \* Start、Owner、または行き先の番号
  lane,      \* "prog" "final" "away"
  lock,
  open,      \* run の記録が「結果はあるが反映が済んでいない」
  released,  \* D3 の保留の解除
  tries,     \* 続きの回数（R5）
  written,   \* カードに書いた行き先
  told,      \* 結果を本人へ知らせた（または待機・完了の記録を残した）
  holdTold,  \* 保留を本人へ知らせた
  asked,     \* 本人がカードを動かした
  returned   \* TODO で担当へ戻した

vars == <<pc, crashes, owners, complete, blocked, todo, recRun, target, mine, used, cardRev, ticketRev, lane, lock,
          open, released, tries, written, told, holdTold, asked, returned>>

MaxTries == 3
Start == 0
Owner == MaxCrash + 2
Targets == 1..(MaxCrash + 1)
Revs == {Start, Owner} \cup Targets

TypeOK ==
  /\ pc \in {"down", "look", "judge", "card", "ticket", "copies", "clear", "ai"}
  /\ {complete, blocked, todo, recRun, lock, open, released, told, holdTold, asked, returned} \subseteq BOOLEAN
  /\ target \in 0..(MaxCrash + 1) /\ mine \in 0..(MaxCrash + 1) /\ used \in 0..(MaxCrash + 1)
  /\ cardRev \in Revs /\ ticketRev \in Revs /\ lane \in {"prog", "final", "away"}
  /\ written \subseteq Targets /\ tries \in 0..MaxTries

\* run が結果を返し、普段の終わり方がこれから判定する所から始める
Init ==
  /\ pc = "judge" /\ crashes = 0 /\ owners = 0 /\ complete \in BOOLEAN /\ blocked \in BOOLEAN /\ todo = FALSE
  /\ recRun = TRUE /\ target = 0 /\ mine = 0 /\ used = 0 /\ cardRev = Start /\ ticketRev = Start /\ lane = "prog"
  /\ lock = TRUE /\ open = TRUE /\ released = FALSE /\ tries = 0 /\ written = {} /\ told = FALSE /\ holdTold = FALSE
  /\ asked = FALSE /\ returned = FALSE

-----------------------------------------------------------------------------
\* 止まる・戻る

Crash ==
  /\ pc \notin {"down", "ai"} /\ crashes < MaxCrash
  /\ crashes' = crashes + 1 /\ pc' = "down" /\ mine' = 0
  /\ UNCHANGED <<owners, complete, blocked, todo, recRun, target, used, cardRev, ticketRev, lane, lock, open, released,
                 tries, written, told, holdTold, asked, returned>>

Restart ==     \* 残った lock を閉じる時、run は「中断」と記録される
  /\ pc = "down" /\ pc' = "look"
  /\ lock' = FALSE /\ open' = (open \/ lock)
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, recRun, target, mine, used, cardRev, ticketRev, lane, released,
                 tries, written, told, holdTold, asked, returned>>

-----------------------------------------------------------------------------
\* 本人

OwnerMoves ==
  /\ owners < MaxOwner /\ pc # "ai" /\ owners' = owners + 1 /\ asked' = TRUE
  /\ lane' \in {"prog", "away"}
  /\ \/ cardRev' = Owner /\ ticketRev' = Owner      \* helper
     \/ lane' # lane /\ UNCHANGED <<cardRev, ticketRev>> \* 手
  /\ UNCHANGED <<pc, crashes, complete, blocked, todo, recRun, target, mine, used, lock, open, released, tries, written,
                 told, holdTold, returned>>

OwnerAddsTodo ==
  /\ owners < MaxOwner /\ pc # "ai" /\ ~todo /\ owners' = owners + 1 /\ todo' = TRUE
  /\ UNCHANGED <<pc, crashes, complete, blocked, recRun, target, mine, used, cardRev, ticketRev, lane, lock, open, released,
                 tries, written, told, holdTold, asked, returned>>

-----------------------------------------------------------------------------
\* runner

Ok(rev, t) == ~CheckRev \/ rev \in {Start, t}
Unchanged == cardRev = Start /\ ticketRev = Start
Held == open /\ ~released

Look ==
  /\ pc = "look"
  /\ IF target > 0
     THEN /\ IF Ok(cardRev, target) /\ Ok(ticketRev, target)
             THEN IF blocked /\ Unchanged
                  THEN target' = 0 /\ UNCHANGED <<pc, mine, recRun, lock, open>>           \* R3 の例外
                  ELSE pc' = "card" /\ mine' = target /\ lock' = TRUE /\ UNCHANGED <<target, recRun, open>>
             ELSE target' = 0 /\ recRun' = FALSE /\ open' = FALSE /\ UNCHANGED <<pc, mine, lock>>  \* T4
          /\ UNCHANGED <<released, tries, holdTold>>
     ELSE IF Held /\ lane = "prog"
     THEN IF Resume /\ recRun /\ complete /\ tries < MaxTries /\ (~CheckRev \/ Unchanged)
          THEN pc' = "judge" /\ lock' = TRUE /\ tries' = tries + 1
               /\ UNCHANGED <<target, mine, recRun, open, released, holdTold>>
          ELSE holdTold' = (holdTold \/ Notify) /\ recRun' = FALSE
               /\ UNCHANGED <<pc, target, mine, lock, open, released, tries>>
     ELSE IF Held
     THEN released' = TRUE /\ recRun' = FALSE /\ UNCHANGED <<pc, target, mine, lock, open, tries, holdTold>>
     ELSE lane = "prog" /\ pc' = "ai"
          /\ UNCHANGED <<target, mine, recRun, lock, open, released, tries, holdTold>>
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, used, cardRev, ticketRev, lane, written, told, asked, returned>>

Judge ==
  /\ pc = "judge"
  /\ IF CheckRev /\ ~Unchanged
     THEN pc' = "clear" /\ open' = FALSE /\ UNCHANGED <<target, mine, used, returned>>    \* 本人の更新が勝つ
     ELSE IF todo
     THEN pc' = "ai" /\ returned' = TRUE /\ open' = FALSE /\ UNCHANGED <<target, mine, used>>
     ELSE /\ used' = used + 1 /\ mine' = used + 1 /\ pc' = "card"
          /\ target' = (IF CommitFirst THEN used + 1 ELSE 0) /\ UNCHANGED <<open, returned>>
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, recRun, cardRev, ticketRev, lane, lock, released, tries,
                 written, told, holdTold, asked>>

WriteCard ==
  /\ pc = "card"
  /\ IF Ok(cardRev, mine) /\ Ok(ticketRev, mine)
     THEN cardRev' = mine /\ lane' = "final" /\ written' = written \cup {mine} /\ pc' = "ticket" /\ UNCHANGED <<mine, lock>>
     ELSE pc' = "look" /\ mine' = 0 /\ lock' = FALSE /\ UNCHANGED <<cardRev, lane, written>>
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, recRun, target, used, ticketRev, open, released, tries, told,
                 holdTold, asked, returned>>

WriteTicket ==
  /\ pc = "ticket"
  /\ IF Ok(cardRev, mine) /\ Ok(ticketRev, mine)
     THEN ticketRev' = mine /\ pc' = "copies" /\ UNCHANGED <<mine, lock>>
     ELSE pc' = "look" /\ mine' = 0 /\ lock' = FALSE /\ UNCHANGED ticketRev
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, recRun, target, used, cardRev, lane, open, released, tries,
                 written, told, holdTold, asked, returned>>

Copies ==
  /\ pc = "copies" /\ told' = TRUE /\ open' = FALSE /\ pc' = "clear"
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, recRun, target, mine, used, cardRev, ticketRev, lane, lock,
                 released, tries, written, holdTold, asked, returned>>

Clear ==       \* 記録を消し、それから lock を外す
  /\ pc = "clear"
  /\ IF recRun THEN recRun' = FALSE /\ target' = 0 /\ UNCHANGED <<pc, mine, lock>>
     ELSE lock' = FALSE /\ mine' = 0 /\ pc' = "look" /\ UNCHANGED <<recRun, target>>
  /\ UNCHANGED <<crashes, owners, complete, blocked, todo, used, cardRev, ticketRev, lane, open, released, tries, written,
                 told, holdTold, asked, returned>>

Runner == Look \/ Judge \/ WriteCard \/ WriteTicket \/ Copies \/ Clear
Next == Crash \/ Restart \/ OwnerMoves \/ OwnerAddsTodo \/ Runner
Spec == Init /\ [][Next]_vars /\ WF_vars(Restart) /\ WF_vars(Runner)

-----------------------------------------------------------------------------
\* 性質

NoRerun == pc = "ai" => (asked \/ returned)                     \* 終わった作業を勝手にもう一度走らせない
MovedOnce == Cardinality(written) <= 1                          \* 1 つの結果で盤を動かすのは 1 回だけ
OwnerKept == [][(cardRev = Owner => cardRev' = Owner) /\ (ticketRev = Owner => ticketRev' = Owner)]_vars
Settles == <>(told \/ holdTold \/ asked \/ returned)            \* 反映・知らせ・本人の操作のどれかに着く
=============================================================================
