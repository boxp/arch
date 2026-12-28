import Std.Data.HashSet

/-!
# Task Board runner: Waiting レーンと待機記録の小さなモデル (BOXP-883)

票 T 1 件と、その依存先の票 D 1 件。規則の日本語での説明・定理との対応・実装との対応・
省いたものは同じディレクトリの README.md にある。正本の仕様は vault の
`Projects/task-board-waiting-lane/spec.md`（規則番号 R3〜R8 はその 4 章）。

- 証明の検査:   `lean WaitModel.lean`
- 手順の生成:   `lean --run WaitModel.lean cover 7 | gzip -n -9 > wait-traces.txt.gz`

時間の単位は 1（実装の再生では 1 時間）。時刻条件は登録の 1 単位後、依存票の期限は登録の 3 単位後。
-/

inductive Lane | ready | prog | waiting | blocked
  deriving DecidableEq, Hashable, Repr

/-- 待機記録の状態（仕様 3 章の状態図）。`pending`・`firing` だけが有効。 -/
inductive RS | pending | firing | fired | consumed | expired | superseded | cancelled
  deriving DecidableEq, Hashable, Repr

structure Rec where
  st : RS
  /-- 登録したときのカードの rev（`board-rev`）。 -/
  rev : Nat
  /-- 発火で書く rev（write-ahead で先に記録する）。 -/
  firedRev : Option Nat := none
  /-- 時刻条件（この時刻以後で成立）。 -/
  due : Option Nat := none
  /-- 依存票の条件があるか（あれば期限 `deadline` も必ずある）。 -/
  dep : Bool := false
  deadline : Nat := 0
  /-- BOXP-903 R4': 期限超過で（条件不成立のまま）担当へ返す発火か。 -/
  late : Bool := false
  /-- BOXP-903 R6': 登録前のカードのレーン・rev・担当（同期が一時的にこの行へ巻き戻すことがある）。 -/
  fromLane : Lane := .blocked
  fromRev : Nat := 0
  fromAgent : Bool := false
  /-- BOXP-903 R6': 登録前の行へ戻っているのを sweep が最初に見た時刻（settle の起点）。 -/
  rbSeen : Option Nat := none
  deriving DecidableEq, Hashable, Repr

structure St where
  clock : Nat := 0
  /-- カードと frontmatter のレーン・rev（モデルでは 1 つ。分かれる途中状態は扱わない）。 -/
  lane : Lane := .blocked
  rev : Nat := 0
  nextRev : Nat := 1
  /-- 担当がエージェント（記録の再開担当）か。偽なら boxp。 -/
  agent : Bool := false
  wr : Option Rec := none
  depDone : Bool := false
  /-- 記録なしの Waiting を最初に見た時刻（R8）。 -/
  orphanSeen : Option Nat := none
  /-- 開始した run の数。 -/
  runs : Nat := 0
  /-- 本人への通知（Waiting → Blocked）の数。 -/
  notices : Nat := 0
  /-- 今の記録が起こした自動の Ready への移動の数（P1）。 -/
  autoReady : Nat := 0
  /-- 今の記録が出した通知の数（P5）。 -/
  recNotices : Nat := 0
  /-- BOXP-903: flag `CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY`（一度 on にしたら戻さない）。 -/
  ownerOnly : Bool := false
  /-- BOXP-1273 R6'': 盤にカードがちょうど 1 枚ある、が成り立たない（同期の途中で消えている）。
  `lane`・`rev`・`agent` はそのとき frontmatter の側を表す。 -/
  lost : Bool := false
  deriving DecidableEq, Hashable, Repr

/-- 登録の種類: 時刻だけ・依存票だけ・両方。 -/
inductive Kind | time | dep | both
  deriving DecidableEq, Hashable, Repr

inductive Ev
  /-- R7: 本人入口 wait-reserve。Blocked か Ready の票を Waiting にする。 -/
  | reserve (k : Kind)
  /-- 時刻が 1 単位進む。 -/
  | tick
  /-- 依存票 D が Done になる。 -/
  | depDone
  /-- 毎 tick の sweep（全部書き終える）。 -/
  | sweep
  /-- 発火の write-ahead（`firing` と `fired-rev`）を書いた直後に落ちる sweep。 -/
  | crashA
  /-- カードと frontmatter を Ready にした直後（Notes と `fired` の前）に落ちる sweep。 -/
  | crashB
  /-- 本人・helper がカードを動かす（新しい rev）。Ready ならエージェント、Blocked なら boxp、Waiting なら担当そのまま。 -/
  | owner (l : Lane)
  /-- runner が Ready のエージェント担当の票で run を始める。 -/
  | start
  /-- 動いている run が Blocked で終わる。 -/
  | runEnd
  /-- wait-cancel（既定の行き先 Blocked・担当 boxp）。動かすのは記録が指しているカードだけ。 -/
  | cancel
  /-- BOXP-903: flag を on にする（R4': 期限超過は本人ではなく担当へ Ready で返す）。 -/
  | flagOn
  /-- BOXP-903 R6': 同期がカードと票を登録前の行（登録前のレーン・rev・担当）へ一時的に巻き戻す。
  有効な記録が Waiting のカードを指しているときだけ起きる。 -/
  | rollback
  /-- BOXP-903 R6': 巻き戻った行が記録の Waiting の行へ戻る（同期の復帰）。 -/
  | restore
  /-- BOXP-1273 R6'': 有効な記録のある票のカードが盤から消える（frontmatter はそのまま）。 -/
  | lose
  /-- BOXP-1273 R6'': 消えたカードが元の行に戻る。 -/
  | found
  deriving Repr

def valid (r : Rec) : Bool := r.st == .pending || r.st == .firing

/-- 条件が全部成立している（R3）。 -/
def met (s : St) (r : Rec) : Bool :=
  (match r.due with | some t => decide (t ≤ s.clock) | none => true) && (!r.dep || s.depDone)

/-- 期限を過ぎた（R4）。依存票の条件があるときだけ期限がある。 -/
def overdue (s : St) (r : Rec) : Bool := r.dep && decide (r.deadline < s.clock)

def freshRev (s : St) : St × Nat := ({ s with nextRev := s.nextRev + 1 }, s.nextRev)

def setRec (s : St) (r : Rec) : St := { s with wr := some r }

/-- 発火の 3 段: 0 = write-ahead だけ、1 = カードと frontmatter まで、2 = 全部。 -/
def fire (s : St) (r : Rec) (stage : Nat) : St :=
  let (s1, fr) := match r.firedRev with
    | some fr => (s, fr)
    | none => freshRev s
  let r1 := { r with st := .firing, firedRev := some fr }
  let s2 := setRec s1 r1
  if stage = 0 then s2 else
  let s3 := if s2.lane = .waiting ∧ s2.rev = r.rev then
      { s2 with lane := .ready, rev := fr, autoReady := s2.autoReady + 1 } else s2
  if stage = 1 then s3 else setRec s3 { r1 with st := .fired }

/-- 有効な記録が今のカードを指している（Waiting で rev 一致、または発火の途中）。 -/
def armed (s : St) : Bool :=
  match s.wr with
  | some r => valid r && (s.lane == .waiting && s.agent && s.rev == r.rev
                           || r.st == .firing && s.lane == .ready && s.agent && some s.rev == r.firedRev)
  | none => false

/-- 登録前の行に居る・カードも票も記録を指さない間の見張り（R6'・R6''）。最初に見た時刻を覚え、
次の時刻以後の sweep で取消にする。 -/
def watch (s : St) (r : Rec) : St :=
  match r.rbSeen with
  | some t => if t < s.clock then setRec s { r with st := .superseded } else s
  | none => setRec s { r with rbSeen := some s.clock }

/-- 記録 1 件の判定（R3・R4・R5・R6）。`stage` は落ちる位置（2 なら落ちない）。 -/
def sweepRec (s : St) (stage : Nat) : St :=
  match s.wr with
  | none => s
  | some r =>
    -- R6''（BOXP-1273）: カードがないときは、票が記録を指していれば何もしない。指していなければ見張る。
    if s.lost ∧ valid r then (if armed s then s else watch s r) else
    match r.st with
    | .pending =>
      if s.lane = .waiting ∧ s.agent ∧ s.rev = r.rev then
        -- R6': 記録の行に戻っていれば巻き戻しの見張りは消す。
        let r := { r with rbSeen := none }
        if met s r then fire s r stage
        else if overdue s r then
          if s.ownerOnly then fire s { r with late := true } stage else
          let (s1, nr) := freshRev s
          setRec { s1 with lane := .blocked, rev := nr, agent := false,
                           notices := s1.notices + 1, recNotices := s1.recNotices + 1 }
                 { r with st := .expired }
        else setRec s r
      -- R6'（flag on）: 登録前の行への巻き戻しは、settle（次の時刻以後の sweep）まで続いたときだけ取消。
      else if s.ownerOnly ∧ s.lane = r.fromLane ∧ s.rev = r.fromRev ∧ s.agent = r.fromAgent then
        watch s r
      else setRec s { r with st := .superseded }
    | .firing =>
      if (s.lane = .waiting ∧ s.agent ∧ s.rev = r.rev)
         ∨ (s.lane = .ready ∧ s.agent ∧ some s.rev = r.firedRev) then fire s r stage
      else setRec s { r with st := .superseded }
    | _ => s

/-- 記録のない Waiting（R8）。最初に見た時刻を覚え、次の時刻以後の sweep で Blocked へ出す。
BOXP-903 R8'（flag on）: 担当がエージェントなら Blocked でなく同じ担当の Ready へ戻し、通知しない。 -/
def sweepOrphan (s : St) : St :=
  if s.lane = .waiting ∧ ¬ armed s ∧ ¬ s.lost then
    match s.orphanSeen with
    | some t =>
      if t < s.clock then
        let (s1, nr) := freshRev s
        if s.ownerOnly ∧ s.agent then
          { s1 with lane := .ready, rev := nr, orphanSeen := none }
        else
        { s1 with lane := .blocked, rev := nr, agent := false, orphanSeen := none,
                  notices := s1.notices + 1 }
      else s
    | none => { s with orphanSeen := some s.clock }
  else { s with orphanSeen := none }

def newRec (s : St) (k : Kind) (rev : Nat) : Rec :=
  match k with
  | .time => { st := .pending, rev := rev, due := some (s.clock + 1),
               fromLane := s.lane, fromRev := s.rev, fromAgent := s.agent }
  | .dep => { st := .pending, rev := rev, dep := true, deadline := s.clock + 3,
              fromLane := s.lane, fromRev := s.rev, fromAgent := s.agent }
  | .both => { st := .pending, rev := rev, due := some (s.clock + 1), dep := true, deadline := s.clock + 3,
               fromLane := s.lane, fromRev := s.rev, fromAgent := s.agent }

/-- 仕様: 1 操作の後の状態。 -/
def step (s : St) : Ev → St
  | .tick => { s with clock := s.clock + 1 }
  | .depDone => { s with depDone := true }
  | .flagOn => { s with ownerOnly := true }
  | .reserve k =>
    if (s.lane = .blocked ∨ s.lane = .ready) ∧ ¬ s.lost then
      let (s1, nr) := freshRev s
      { s1 with lane := .waiting, rev := nr, agent := true, wr := some (newRec s k nr),
                autoReady := 0, recNotices := 0 }
    else s
  | .sweep => sweepOrphan (sweepRec s 2)
  | .crashA => sweepRec s 0
  | .crashB => sweepRec s 1
  | .owner l =>
    if l = .prog ∨ s.lost then s else
    let (s1, nr) := freshRev s
    { s1 with lane := l, rev := nr,
              agent := match l with | .ready => true | .blocked => false | _ => s.agent }
  | .start =>
    if s.lane = .ready ∧ s.agent ∧ ¬ s.lost then
      -- 実装の開始はカードの rev を変えない（レーンだけ In Progress へ）。
      let s2 := { s with lane := .prog, runs := s.runs + 1 }
      match s.wr with
      | some r =>
        if (r.st = .firing ∨ r.st = .fired) ∧ r.firedRev = some s.rev then
          setRec s2 { r with st := .consumed } else s2
      | none => s2
    else s
  | .runEnd =>
    if s.lane = .prog ∧ ¬ s.lost then
      let (s1, nr) := freshRev s
      { s1 with lane := .blocked, rev := nr, agent := false }
    else s
  | .cancel =>
    match s.wr with
    | some r =>
      if valid r ∧ ¬ s.lost then
        let s1 := setRec s { r with st := .cancelled }
        -- 記録が指しているカードだけを動かす: 登録時のままの Waiting、または発火の途中（`firing`）で
        -- 既に fired-rev の Ready へ戻ったカード（review P1: 取消を指定どおり Blocked へ出し、run を始めさせない）。
        -- 本人が別の rev で Waiting/Ready に置いたカードは本人の変更なので取消では動かさない（Waiting なら R8 に任せる）。
        if (s.lane = .waiting ∧ s.agent ∧ s.rev = r.rev)
           ∨ (r.st = .firing ∧ s.lane = .ready ∧ s.agent ∧ some s.rev = r.firedRev) then
          let (s2, nr) := freshRev s1
          { s2 with lane := .blocked, rev := nr, agent := false }
        else s1
      else s
    | none => s
  | .rollback =>
    match s.wr with
    | some r =>
      if r.st = .pending ∧ s.lane = .waiting ∧ s.agent ∧ s.rev = r.rev ∧ ¬ s.lost then
        { s with lane := r.fromLane, rev := r.fromRev, agent := r.fromAgent }
      else s
    | none => s
  | .restore =>
    match s.wr with
    | some r =>
      if r.st = .pending ∧ s.lane = r.fromLane ∧ s.rev = r.fromRev ∧ s.agent = r.fromAgent ∧ ¬ s.lost then
        { s with lane := .waiting, rev := r.rev, agent := true }
      else s
    | none => s
  | .lose =>
    match s.wr with
    | some r => if valid r then { s with lost := true } else s
    | none => s
  | .found => { s with lost := false }

/-! ## 証明（モデルについて、全ての操作順で成り立つ） -/

/-- 不変条件: rev は払い出し済みで、記録の rev・fired-rev も払い出し済み。
`fired` 以降の記録は fired-rev を持つ。自動の Ready 移動と通知は記録 1 件で高々 1 回で、
自動移動があれば記録は `firing` 以降、通知があれば `expired`。 -/
def Good (s : St) : Prop :=
  s.rev < s.nextRev
  ∧ (∀ r, s.wr = some r →
      r.rev < s.nextRev
      ∧ r.fromRev < r.rev
      ∧ (∀ fr, r.firedRev = some fr → fr < s.nextRev ∧ r.rev < fr)
      ∧ (r.st = .pending → r.firedRev = none)
      ∧ (r.st = .fired ∨ r.st = .consumed ∨ r.st = .firing → r.firedRev.isSome)
      ∧ s.autoReady ≤ 1
      ∧ (s.autoReady = 1 → r.st ≠ .pending)
      ∧ (s.autoReady = 1 ∧ r.st = .firing → ∃ fr, r.firedRev = some fr ∧ s.rev ≥ fr)
      ∧ s.recNotices ≤ 1
      ∧ (s.recNotices = 1 → r.st = .expired)
      ∧ (s.autoReady = 1 → s.recNotices = 0)
      ∧ (r.st = .firing → met s r = true ∨ r.late = true)
      ∧ (r.late = true → overdue s r = true ∧ s.ownerOnly = true))
  ∧ (s.wr = none → s.autoReady = 0 ∧ s.recNotices = 0)

inductive Reachable : St → Prop
  | init : Reachable {}
  | step (s : St) (e : Ev) : Reachable s → Reachable (step s e)

theorem good_init : Good {} := by
  simp [Good]

macro "unfold_model" : tactic =>
  `(tactic| simp only [step, sweepRec, watch, sweepOrphan, fire, freshRev, setRec, newRec] at *)

macro "good_one" : tactic =>
  `(tactic| (
    intro s h
    obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
    obtain ⟨h1, h2, h3⟩ := h
    simp only at h1 h2 h3
    cases wr with
    | none =>
      have := h3 rfl
      unfold_model <;> simp only [Good, apply_ite St.rev, apply_ite St.nextRev, apply_ite St.wr, apply_ite St.autoReady, apply_ite St.recNotices] <;> grind (splits := 60) [valid, met, overdue]
    | some r =>
      obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
      have h2' := h2 _ rfl
      clear h2 h3
      cases st <;> cases fr <;> unfold_model <;> simp only [Good, apply_ite St.rev, apply_ite St.nextRev, apply_ite St.wr, apply_ite St.autoReady, apply_ite St.recNotices] <;> grind (splits := 60) [valid, met, overdue]))

set_option maxHeartbeats 4000000

theorem good_tick : ∀ s, Good s → Good (step s .tick) := by good_one
theorem good_depDone : ∀ s, Good s → Good (step s .depDone) := by good_one
theorem good_reserve (k : Kind) : ∀ s, Good s → Good (step s (.reserve k)) := by cases k <;> good_one
theorem good_sweep : ∀ s, Good s → Good (step s .sweep) := by good_one
theorem good_crashA : ∀ s, Good s → Good (step s .crashA) := by good_one
theorem good_crashB : ∀ s, Good s → Good (step s .crashB) := by good_one
theorem good_owner (l : Lane) : ∀ s, Good s → Good (step s (.owner l)) := by cases l <;> good_one
theorem good_start : ∀ s, Good s → Good (step s .start) := by good_one
theorem good_runEnd : ∀ s, Good s → Good (step s .runEnd) := by good_one
theorem good_cancel : ∀ s, Good s → Good (step s .cancel) := by good_one
theorem good_flagOn : ∀ s, Good s → Good (step s .flagOn) := by good_one
theorem good_rollback : ∀ s, Good s → Good (step s .rollback) := by good_one
theorem good_restore : ∀ s, Good s → Good (step s .restore) := by good_one

theorem good_lose : ∀ s, Good s → Good (step s .lose) := by good_one
theorem good_found : ∀ s, Good s → Good (step s .found) := by good_one

theorem good_step (s : St) (e : Ev) (h : Good s) : Good (step s e) := by
  cases e with
  | tick => exact good_tick s h
  | depDone => exact good_depDone s h
  | reserve k => exact good_reserve k s h
  | sweep => exact good_sweep s h
  | crashA => exact good_crashA s h
  | crashB => exact good_crashB s h
  | owner l => exact good_owner l s h
  | start => exact good_start s h
  | runEnd => exact good_runEnd s h
  | cancel => exact good_cancel s h
  | flagOn => exact good_flagOn s h
  | rollback => exact good_rollback s h
  | restore => exact good_restore s h
  | lose => exact good_lose s h
  | found => exact good_found s h

theorem good_reachable (s : St) (h : Reachable s) : Good s := by
  induction h with
  | init => exact good_init
  | step s e _ ih => exact good_step s e ih

/-- P1: 1 つの記録による自動の Ready への移動は、途中で落ちて続きから再開しても、どの順序でも高々 1 回。 -/
theorem one_resume_per_record (s : St) (h : Reachable s) : s.autoReady ≤ 1 := by
  have g := good_reachable s h
  obtain ⟨_, h2, h3⟩ := g
  cases hr : s.wr with
  | none => have := h3 hr; omega
  | some r => exact (h2 r hr).2.2.2.2.2.1

/-- P2: sweep が Waiting のカードを Ready へ移すのは、条件が全部成立しているときだけ（flag off）。
flag on（BOXP-903 R4'）では、それに加えて依存票の期限を過ぎたとき（担当へ返す）だけ。
flag on（BOXP-903 R8'）では、記録のない Waiting をエージェント担当のまま Ready へ返すこともある。 -/
theorem resume_only_when_met_or_late (s : St) (hs : Reachable s) (e : Ev) (he : e = .sweep ∨ e = .crashB)
    (hw : s.lane = .waiting) (hr : (step s e).lane = .ready) :
    (∃ r, s.wr = some r ∧ (met s r = true ∨ (s.ownerOnly = true ∧ overdue s r = true)))
    ∨ (s.ownerOnly = true ∧ s.agent = true) := by
  have g := good_reachable s hs
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  simp only at hw; subst hw
  cases wr with
  | none => rcases he with rfl | rfl <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]
  | some r =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    have h2' := h2 _ rfl
    clear h2
    cases st <;> rcases he with rfl | rfl <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

theorem resume_only_when_met (s : St) (hs : Reachable s) (e : Ev) (he : e = .sweep ∨ e = .crashB)
    (hoff : s.ownerOnly = false)
    (hw : s.lane = .waiting) (hr : (step s e).lane = .ready) :
    ∃ r, s.wr = some r ∧ met s r = true := by
  rcases resume_only_when_met_or_late s hs e he hw hr with ⟨r, h1, h2⟩ | ⟨h, -⟩
  · exact ⟨r, h1, by rcases h2 with h | ⟨h, -⟩ <;> simp_all⟩
  · simp_all

/-- BOXP-903 R4': flag on では、待機記録の判定（sweep の記録の部分）はカードを Blocked へ出さず、
本人へも通知しない（期限超過は担当へ Ready で返す）。 -/
theorem owner_only_record_never_blocks (s : St) (ho : s.ownerOnly = true) (hw : s.lane = .waiting) (k : Nat) :
    (sweepRec s k).lane ≠ .blocked ∧ (sweepRec s k).notices = s.notices := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  simp only at ho hw; subst ho hw
  cases wr with
  | none => simp [sweepRec]
  | some r =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    cases st <;> cases fr <;> simp only [sweepRec, watch, fire, freshRev, setRec] <;> grind (splits := 60) [valid, met, overdue]

/-- BOXP-903 R4': flag on で、期限を過ぎ条件が成立していない記録は、落ちない sweep で担当のまま Ready へ戻る。 -/
theorem owner_only_overdue_returns_to_agent (s : St) (r : Rec) (ho : s.ownerOnly = true)
    (hr : s.wr = some r) (hp : r.st = .pending) (hw : s.lane = .waiting) (ha : s.agent = true)
    (hv : s.rev = r.rev) (hm : met s r = false) (hd : overdue s r = true)
    (hlost : s.lost = false) :
    (step s .sweep).lane = .ready ∧ (step s .sweep).agent = true ∧ (step s .sweep).notices = s.notices := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
  simp only at ho hr hp hw ha hv hm hd hlost; subst hlost; subst ho hw ha hp; cases hr
  cases fr <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P2: sweep・落ちる sweep・時刻の進行・依存票の完了は run を始めない（期限超過で Blocked へ出しても run は起きない）。 -/
theorem sweep_starts_no_run (s : St) (e : Ev)
    (he : e = .sweep ∨ e = .crashA ∨ e = .crashB ∨ e = .tick ∨ e = .depDone) :
    (step s e).runs = s.runs := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  cases wr with
  | none => rcases he with rfl | rfl | rfl | rfl | rfl <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]
  | some r =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    cases st <;> rcases he with rfl | rfl | rfl | rfl | rfl <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P2: Waiting の票では run は始まらない（R2）。 -/
theorem waiting_never_starts (s : St) (h : s.lane = .waiting) : step s .start = s := by
  simp [step, h]

/-- P3: 落ちずに終わった sweep の後には、発火の途中の記録は残らない（書きかけは次の sweep で解消する）。 -/
theorem sweep_finishes_firing (s : St) (h : Reachable s) (r : Rec)
    (hl : s.lost = false) (hr : (step s .sweep).wr = some r) : r.st ≠ .firing := by
  have g := good_reachable s h
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  simp only at h2
  cases wr with
  | none => unfold_model; grind (splits := 60) [valid, met, overdue, armed]
  | some r0 =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r0
    cases st <;> cases fr <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P3: sweep の後、カードが Waiting なら、有効な記録がそのカードを指しているか、
記録のない Waiting として見張られている（次の時刻以後の sweep で Blocked へ出る）。 -/
theorem sweep_waiting_is_armed_or_watched (s : St) (hl : s.lost = false) (hw : (step s .sweep).lane = .waiting) :
    armed (step s .sweep) = true ∨ (step s .sweep).orphanSeen.isSome := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  cases wr with
  | none => unfold_model; grind (splits := 60) [valid, met, overdue, armed]
  | some r =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    cases st <;> cases fr <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P3: 記録のない Waiting は、見張りを始めた後、時刻が進んだ次の sweep で Waiting を出る。
担当が boxp か flag off なら Blocked へ（R8）。 -/
theorem orphan_leaves_waiting (s : St) (hw : s.lane = .waiting) (ha : armed s = false)
    (ho : ∃ t, s.orphanSeen = some t ∧ t < s.clock)
    (hn : sweepRec s 2 = s) (hb : ¬ (s.ownerOnly = true ∧ s.agent = true))
    (hl : s.lost = false) :
    (step s .sweep).lane = .blocked := by
  obtain ⟨t, ht, hlt⟩ := ho
  simp only [step, hn, sweepOrphan, hw, ha, ht, hlt, freshRev]
  simp [hb, hl]

/-- BOXP-903 R8': flag on で担当がエージェントなら、記録のない Waiting は同じ担当の Ready へ戻り、
本人へ通知しない。 -/
theorem owner_only_orphan_returns_to_agent (s : St) (hw : s.lane = .waiting) (ha : armed s = false)
    (ho : ∃ t, s.orphanSeen = some t ∧ t < s.clock)
    (hn : sweepRec s 2 = s) (hf : s.ownerOnly = true) (hg : s.agent = true)
    (hl : s.lost = false) :
    (step s .sweep).lane = .ready ∧ (step s .sweep).agent = true ∧ (step s .sweep).notices = s.notices := by
  obtain ⟨t, ht, hlt⟩ := ho
  simp only [step, hn, sweepOrphan, hw, ha, ht, hlt, freshRev]
  simp [hf, hg, hl]

/-- P4: 本人・helper がカードを動かした後、その時点の記録はもうカードを指さない（自動の移動はもう起きない）。 -/
theorem owner_move_disarms (s : St) (h : Reachable s) (l : Lane) (hl : l ≠ .prog)
    (hlost : s.lost = false) :
    armed (step s (.owner l)) = false := by
  have g := good_reachable s h
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  simp only at h2
  cases wr with
  | none => cases l <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]
  | some r =>
    have h2' := h2 _ rfl
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    cases l <;> cases fr <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P4: 記録がカードを指していなければ、sweep はその記録でカードを Ready へ動かさない
（記録を superseded にするだけ。R8 による Blocked への移動は別の規則）。
flag on でエージェント担当なら R8' が記録なしの Waiting を Ready へ返すが、記録による自動移動には数えない。 -/
theorem disarmed_record_does_not_resume (s : St) (ha : armed s = false) (hl : s.lane ≠ .ready) :
    ((step s .sweep).lane ≠ .ready ∨ (s.ownerOnly = true ∧ s.agent = true))
    ∧ (step s .sweep).autoReady = s.autoReady := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  cases wr with
  | none => unfold_model; grind (splits := 60) [valid, met, overdue, armed]
  | some r =>
    obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
    cases st <;> cases fr <;> unfold_model <;> grind (splits := 60) [valid, met, overdue, armed]

/-- P5: 1 つの記録による本人への通知は高々 1 回。 -/
theorem one_notice_per_record (s : St) (h : Reachable s) : s.recNotices ≤ 1 := by
  have g := good_reachable s h
  obtain ⟨_, h2, h3⟩ := g
  cases hr : s.wr with
  | none => have := h3 hr; omega
  | some r => exact (h2 r hr).2.2.2.2.2.2.2.2.1

/-- P5: 1 つの記録が自動で再開したなら、その記録は通知を出していない（再開と期限超過は両立しない）。 -/
theorem resume_and_notice_exclusive (s : St) (h : Reachable s) (ha : s.autoReady = 1) : s.recNotices = 0 := by
  have g := good_reachable s h
  obtain ⟨_, h2, h3⟩ := g
  cases hr : s.wr with
  | none => have := h3 hr; omega
  | some r => exact (h2 r hr).2.2.2.2.2.2.2.2.2.2.1 ha

/-- BOXP-903 R6': 同期が登録前の行へ巻き戻したカードは、settle（巻き戻しを最初に見た時刻より後の時刻）までは
記録を終端にしない（flag on）。sweep はカードを動かさず通知もせず、記録は `pending` のまま。 -/
theorem rollback_within_settle_keeps_record (s : St) (hs : Reachable s) (ho : s.ownerOnly = true) (r : Rec) (hr : s.wr = some r)
    (hp : r.st = .pending) (hf : s.lane = r.fromLane ∧ s.rev = r.fromRev ∧ s.agent = r.fromAgent)
    (hset : ∀ t, r.rbSeen = some t → ¬ t < s.clock) (k : Nat) :
    ∃ r', (sweepRec s k).wr = some r' ∧ r'.st = .pending
      ∧ (sweepRec s k).lane = s.lane ∧ (sweepRec s k).rev = s.rev ∧ (sweepRec s k).notices = s.notices := by
  have g := good_reachable s hs
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
  simp only at ho hr hp hf hset h2; subst hp ho; cases hr
  have h2' := h2 _ rfl
  clear h2
  cases rbs <;> simp only [sweepRec, watch, setRec] <;> grind (splits := 60) [valid, met, overdue]

/-- BOXP-903 R6': 巻き戻しが settle を超えて続いたら（本人の移動と区別できないので）sweep は記録を取消にする。
カードは動かさない（登録前の行のまま。そのレーンの通常の決まりに従う）。 -/
theorem rollback_settled_supersedes (s : St) (hs : Reachable s) (r : Rec) (hr : s.wr = some r)
    (hp : r.st = .pending) (hf : s.lane = r.fromLane ∧ s.rev = r.fromRev ∧ s.agent = r.fromAgent)
    (t : Nat) (ht : r.rbSeen = some t) (hlt : t < s.clock) (k : Nat) :
    (sweepRec s k).wr = some { r with st := .superseded } ∧ (sweepRec s k).lane = s.lane
      ∧ (sweepRec s k).rev = s.rev := by
  have g := good_reachable s hs
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
  simp only at hr hp hf ht hlt h2; subst hp ht; cases hr
  have h2' := h2 _ rfl
  clear h2
  simp only [sweepRec, watch, setRec] <;> grind (splits := 60) [valid, met, overdue, armed]

/-- BOXP-903 R6': 巻き戻しから記録の行へ戻れば、記録は再びカードを指す（自動再開できる）。 -/
theorem restore_rearms (s : St) (r : Rec) (hr : s.wr = some r) (hp : r.st = .pending)
    (hf : s.lane = r.fromLane ∧ s.rev = r.fromRev ∧ s.agent = r.fromAgent) (hlost : s.lost = false) :
    armed (step s .restore) = true := by
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  simp only at hr hf hlost; subst hr hlost
  simp [step, armed, valid, hp, hf]

/-- BOXP-903 R6': 本人・helper の移動（新しい rev）は巻き戻しと取り違えない。次の sweep で記録は取消になる。 -/
theorem owner_move_then_sweep_supersedes (s : St) (hs : Reachable s) (l : Lane) (hl : l ≠ .prog)
    (hlost : s.lost = false) (r : Rec) (hr : s.wr = some r) (hp : r.st = .pending) :
    ∃ r', (sweepRec (step s (.owner l)) 2).wr = some r' ∧ r'.st = .superseded := by
  have g := good_reachable s hs
  obtain ⟨clock, lane, rev, nextRev, agent, wr, depDone, orphanSeen, runs, notices, autoReady, recNotices, ownerOnly, lost⟩ := s
  obtain ⟨-, h2, -⟩ := g
  obtain ⟨st, rrev, fr, due, dep, dl, late, fl, frv, fa, rbs⟩ := r
  simp only at hr hp h2; subst hp; cases hr
  obtain ⟨h1, h0, -⟩ := h2 _ rfl
  simp only at h1 h0
  have e1 : nextRev ≠ rrev := by omega
  have e2 : nextRev ≠ frv := by omega
  cases l <;> simp_all [step, sweepRec, freshRev, setRec]

/-- BOXP-1273 R6'': カードが消えていても票が記録を指していれば、sweep（途中で落ちるものも）は何も変えない。
条件が成立していても、期限を過ぎていても同じ。 -/
theorem lost_card_keeps_record (s : St) (hl : s.lost = true) (ha : armed s = true) (k : Nat) :
    sweepRec s k = s := by
  cases hw : s.wr with
  | none => simp [armed, hw] at ha
  | some r =>
    have hv : valid r = true := by simp [armed, hw] at ha; exact ha.1
    simp [sweepRec, hw, hl, hv, ha]

/-- BOXP-1273 R6'': カードが消えて、その間に sweep が走り、元の行に戻ると、記録は前と同じ
（見張りの `orphanSeen` だけは、記録が指しているカードなのでどのみち空になる）。 -/
theorem lost_and_found_is_invisible (s : St) (hl : s.lost = false) (ha : armed s = true) :
    step (step (step s .lose) .sweep) .found = { s with orphanSeen := none } := by
  cases hw : s.wr with
  | none => simp [armed, hw] at ha
  | some r =>
    have hv : valid r = true := by simp [armed, hw] at ha; exact ha.1
    have e : step s .lose = { s with lost := true } := by simp [step, hw, hv]
    have ha' : armed { s with lost := true } = true := by simpa [armed] using ha
    rw [e]
    simp only [step, lost_card_keeps_record { s with lost := true } rfl ha' 2, sweepOrphan]
    simp [hl, hw]

/-- BOXP-1273 R6'': カードが消えている間の sweep は、カードも担当も動かさず、通知も run の開始もしない。 -/
theorem lost_card_never_moves (s : St) (hl : s.lost = true) (hv : ∀ r, s.wr = some r → valid r = true) :
    (step s .sweep).lane = s.lane ∧ (step s .sweep).rev = s.rev ∧ (step s .sweep).agent = s.agent
      ∧ (step s .sweep).notices = s.notices ∧ (step s .sweep).runs = s.runs := by
  cases hw : s.wr with
  | none => simp [step, sweepRec, sweepOrphan, hw, hl]
  | some r =>
    have := hv r hw
    cases ha : armed s <;> cases hs : r.rbSeen <;>
      simp [step, sweepRec, sweepOrphan, watch, setRec, hw, hl, this, ha, hs] <;> split <;> simp_all

/-- BOXP-1273 R6'': カードがなく票も記録を指していないとき、settle までは取消にせず、超えたら取消にする。 -/
theorem lost_and_disarmed_settles (s : St) (r : Rec) (hl : s.lost = true) (hr : s.wr = some r)
    (hv : valid r = true) (ha : armed s = false) (k : Nat) :
    (∀ t, r.rbSeen = some t → t < s.clock → (sweepRec s k).wr = some { r with st := .superseded })
    ∧ ((∀ t, r.rbSeen = some t → ¬ t < s.clock) → ∃ r', (sweepRec s k).wr = some r' ∧ r'.st = r.st) := by
  cases hs : r.rbSeen <;> simp [sweepRec, watch, setRec, hr, hl, hv, ha, hs]
  constructor <;> intro h
  · simp [h]
  · have : ¬ _ < s.clock := Nat.not_lt.mpr h
    simp [this, hr]

/-! ## テストケースの機械生成 -/

def evs : List Ev :=
  [.reserve .time, .reserve .dep, .reserve .both, .tick, .depDone, .sweep, .crashA, .crashB,
   .owner .ready, .owner .blocked, .owner .waiting, .start, .runEnd, .cancel, .rollback, .restore, .lose, .found]

def ev2s : Ev → String
  | .reserve .time => "Rt" | .reserve .dep => "Rd" | .reserve .both => "Rb"
  | .tick => "t" | .depDone => "D" | .sweep => "s" | .crashA => "xa" | .crashB => "xb"
  | .owner .ready => "or" | .owner .blocked => "ob" | .owner .waiting => "ow" | .owner .prog => "op"
  | .start => "S" | .runEnd => "E" | .cancel => "C" | .flagOn => "F"
  | .rollback => "rb" | .restore => "rr"
  | .lose => "lo" | .found => "fo"

def lane2s : Lane → String
  | .ready => "R" | .prog => "P" | .waiting => "W" | .blocked => "B"

def rs2s : RS → String
  | .pending => "p" | .firing => "f" | .fired => "F" | .consumed => "c"
  | .expired => "e" | .superseded => "s" | .cancelled => "x"

/-- 1 操作の後に実装から読めるもの: レーン、担当（a = エージェント、b = boxp）、
記録の状態、カードの rev が記録の rev（r）か fired-rev（f）か、開始した run の数、通知の数。 -/
def obs (s : St) : String :=
  let (st, rv) := match s.wr with
    | none => ("-", "-")
    | some r => (rs2s r.st,
        if s.rev = r.rev then "r" else if some s.rev = r.firedRev then "f"
        else if s.rev = r.fromRev then "o" else "-")
  if s.lost then s!"L-{st}-{s.runs}{s.notices}" else
  s!"{lane2s s.lane}{if s.agent then "a" else "b"}{st}{rv}{s.runs}{s.notices}"

def line (revPath : List Ev) : String :=
  let t := revPath.reverse
  let (_, os) := t.foldl (fun (s, os) e => let s' := step s e; (s', obs s' :: os)) (({} : St), [])
  ",".intercalate (t.map ev2s) ++ "|" ++ ",".intercalate os.reverse

/-- 状態の同一視: 再生で比べられない内部の数（rev の通し番号）を、観測できる形に落とす。 -/
structure Key where
  clock : Nat
  lane : Lane
  agent : Bool
  wrk : Option (RS × Bool × Bool × Option Nat × Bool × Nat)
  rbk : Option (Bool × Lane × Bool × Option Nat)
  late : Option Bool
  depDone : Bool
  orphan : Option Nat
  runs : Nat
  notices : Nat
  autoReady : Nat
  recNotices : Nat
  ownerOnly : Bool
  lost : Bool
  deriving DecidableEq, Hashable

def key (s : St) : Key :=
  { clock := s.clock, lane := s.lane, agent := s.agent, depDone := s.depDone,
    orphan := s.orphanSeen.map (s.clock - ·), runs := s.runs, notices := s.notices,
    autoReady := s.autoReady, recNotices := s.recNotices, ownerOnly := s.ownerOnly, lost := s.lost,
    wrk := s.wr.map fun r => (r.st, s.rev = r.rev, some s.rev = r.firedRev,
                               r.due.map (· - s.clock), r.dep, r.deadline - s.clock),
    late := s.wr.map (·.late),
    rbk := s.wr.map fun r => (s.rev = r.fromRev, r.fromLane, r.fromAgent, r.rbSeen.map (s.clock - ·)) }

/-- 初期状態から `depth - 1` 手以内で届く全ての状態（`key` で同一視）について、
そこからの全操作を 1 回ずつ通る手順の集合。 -/
def cover (depth : Nat) : IO Unit := do
  -- 初期状態は flag off と、最初の手で flag を on にしたもの（BOXP-903）の 2 つ。
  let on := step {} .flagOn
  let mut seen : Std.HashSet Key := (Std.HashSet.emptyWithCapacity.insert (key {})).insert (key on)
  let mut frontier : List (St × List Ev) := [({}, []), (on, [.flagOn])]
  for _ in [0:depth] do
    let mut next : List (St × List Ev) := []
    for (s, p) in frontier do
      for e in evs do
        let s' := step s e
        if seen.contains (key s') then
          IO.println (line (e :: p))
        else
          seen := seen.insert (key s')
          next := (s', e :: p) :: next
    frontier := next.reverse
  for (_, p) in frontier do
    IO.println (line p)

def main (args : List String) : IO Unit := do
  match args with
  | ["cover", n] => cover n.toNat!
  | _ => IO.eprintln "usage: lean --run WaitModel.lean cover DEPTH"
