/-! BOXP-1497: one 【承認】 of a ticket's Conditions under direct edits, the commands and the
record (`conditions_seal`). Rules: vault Projects/task-board-conditions/spec.md 5-8, 10. -/

/-- The text of the line: as registered, or changed by hand. -/
inductive Text where
  | orig | changed
  deriving Repr, DecidableEq

inductive Line where
  | absent
  | live (t : Text)
  | handCancelled (t : Text)
  | cmdCancelled (t : Text)
  deriving Repr, DecidableEq

/-- The record: nothing yet, as a command wrote it, a recorded direct edit, recorded as
gone, or gone and then cancelled by the Owner path. -/
inductive Entry where
  | none
  | command (l : Line)
  | direct (l : Line)
  | gone
  | withdrawn
  deriving Repr, DecidableEq

structure State where
  line : Line
  entry : Entry
  deriving Repr, DecidableEq

inductive Action where
  | register | edit | remove | paste | handCancel | cmdCancel | record
  deriving Repr, DecidableEq

open Text Line Entry Action

/-- Rule 10: bring the record up to the section. -/
def observe (s : State) : State :=
  match s.line, s.entry with
  | absent, .none => s
  | absent, withdrawn => s
  | absent, _ => { s with entry := gone }
  | l, e => if e = command l ∨ e = direct l then s else { s with entry := direct l }

def step (s : State) : Action → State
  -- An id is registered once; registering again makes another item, outside this model.
  | register => if s = ⟨absent, .none⟩ then ⟨live orig, command (live orig)⟩ else s
  | edit => match s.line with
    | live _ => { s with line := live changed }
    | _ => s
  | remove => { s with line := absent }
  | paste => { s with line := live orig }
  | handCancel => match s.line with
    | live t => { s with line := handCancelled t }
    | _ => s
  | cmdCancel => match s.line, s.entry with
    | live t, _ => ⟨cmdCancelled t, command (cmdCancelled t)⟩
    | absent, .none => s
    | absent, _ => ⟨absent, withdrawn⟩
    | _, _ => s
  | record => observe s

/-- Rule 5: only the line exactly as the Owner path registered it counts. -/
def effective (s : State) : Bool := s.line = live orig ∧ s.entry = command (live orig)

def run (s : State) (as : List Action) : State := as.foldl step s

/-- Rule 6: no step but `register` makes the record say "registered as it is". -/
theorem record_only_by_register (s : State) (a : Action) (ha : a ≠ register)
    (h : s.entry ≠ command (live orig)) : (step s a).entry ≠ command (live orig) := by
  obtain ⟨l, e⟩ := s
  cases a <;> cases l <;> cases e <;> simp_all [step, observe] <;> split <;> simp_all

/-- Rule 6 over every order and length: without `register`, an approval whose record is
not "registered as it is" never takes effect. -/
theorem never_effective (as : List Action) (s : State) (hr : register ∉ as)
    (h : s.entry ≠ command (live orig)) : effective (run s as) = false := by
  induction as generalizing s with
  | nil => simp [run, effective, h]
  | cons a as ih =>
    simp only [List.mem_cons, not_or] at hr
    exact ih (step s a) hr.2 (record_only_by_register s a (fun e => hr.1 e.symm) h)

/-- Rule 7: every way of taking the approval back works at once. -/
theorem withdrawal_at_once (s : State) (a : Action)
    (ha : a = edit ∨ a = remove ∨ a = handCancel ∨ a = cmdCancel) :
    effective (step s a) = false := by
  obtain ⟨l, e⟩ := s
  rcases ha with rfl | rfl | rfl | rfl <;> cases l <;> cases e <;> simp [step, effective]

/-- A recorded line other than the registered one leaves no "registered as it is". -/
theorem record_of_other_line (s : State) (h : s.line ≠ live orig) :
    (observe s).entry ≠ command (live orig) := by
  obtain ⟨l, e⟩ := s
  cases l <;> cases e <;> simp only [observe] <;> (try split) <;> simp_all <;> grind

theorem withdrawal_changes_line (s : State) (a : Action)
    (ha : a = edit ∨ a = remove ∨ a = handCancel ∨ a = cmdCancel) :
    (step s a).line ≠ live orig := by
  obtain ⟨l, e⟩ := s
  rcases ha with rfl | rfl | rfl | rfl <;> cases l <;> cases e <;> simp [step]

/-- Rule 6: once a withdrawal is recorded, pasting the line back (or anything else but
registering) does not bring it back. -/
theorem recorded_withdrawal_is_final (s : State) (a : Action) (as : List Action)
    (ha : a = edit ∨ a = remove ∨ a = handCancel ∨ a = cmdCancel) (hr : register ∉ as) :
    effective (run (step (step s a) record) as) = false :=
  never_effective as _ hr (record_of_other_line _ (withdrawal_changes_line s a ha))

/-- Rule 10: recording twice is recording once, and it changes no line and no effect. -/
theorem record_idempotent (s : State) : observe (observe s) = observe s := by
  obtain ⟨l, e⟩ := s
  cases l with
  | absent => cases e <;> rfl
  | live t => by_cases h : e = command (live t) ∨ e = direct (live t) <;> simp [observe, h]
  | handCancelled t =>
    by_cases h : e = command (handCancelled t) ∨ e = direct (handCancelled t) <;> simp [observe, h]
  | cmdCancelled t =>
    by_cases h : e = command (cmdCancelled t) ∨ e = direct (cmdCancelled t) <;> simp [observe, h]
theorem record_keeps (s : State) : (observe s).line = s.line ∧ effective (observe s) = effective s := by
  obtain ⟨l, e⟩ := s
  cases l <;> cases e <;> simp [observe, effective] <;> split <;> simp_all
  intro h1 h2
  simp_all

def letter : Action → String
  | register => "R" | edit => "E" | remove => "D" | paste => "P"
  | handCancel => "H" | cmdCancel => "C" | record => "O"
def entryName : Entry → String
  | .none => "none" | command _ => "command" | direct _ => "direct"
  | gone => "gone" | withdrawn => "withdrawn"

def sequences : Nat → List (List Action)
  | 0 => [[]]
  | n + 1 => (sequences n).flatMap fun as =>
      [register, edit, remove, paste, handCancel, cmdCancel, record].map (as ++ [·])

#eval show IO Unit from do
  for n in [1, 2, 3, 4] do
    for as in sequences n do
      let s := run ⟨absent, .none⟩ as
      IO.println s!"{String.join (as.map letter)} {if effective s then "effective" else "-"} {entryName s.entry}"
