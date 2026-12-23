inductive Note | blank | cancelled | other deriving DecidableEq, Repr
inductive Event | cancel | record | input | error | second deriving DecidableEq, Repr
/-- `left` は取消案内が消えるまでの秒数。案内がない間は 0。 -/
structure State where
  note : Note
  left : Nat
deriving DecidableEq, Repr

def step (s : State) : Event → State
 | .cancel => ⟨.cancelled, 2⟩
 | .record | .error => ⟨.other, 0⟩
 | .input => if s.note = .cancelled then ⟨.blank, 0⟩ else s
 | .second => if s.note = .cancelled then (if s.left ≤ 1 then ⟨.blank, 0⟩ else ⟨.cancelled, s.left - 1⟩) else s

/-- 規則 1: どの状態から取り消しても、1 秒後は表示し、2 秒後に消える（連続の取消は数え直す）。 -/
theorem visible_after_one (s : State) : (step (step s .cancel) .second).note = .cancelled := rfl
theorem gone_after_two (s : State) : (step (step (step s .cancel) .second) .second).note = .blank := rfl
/-- 規則 2: 入力と次の録音で、すぐ取消案内でなくなる。 -/
theorem input_dismisses (s : State) : (step s .input).note ≠ .cancelled := by
  by_cases h : s.note = .cancelled <;> simp [step, h]
theorem record_dismisses (s : State) : (step s .record).note = .other := rfl
/-- 規則 3: 時間経過と入力は、別の表示を消さない。 -/
theorem second_keeps_other (s : State) (h : s.note = .other) : step s .second = s := by simp [step, h]
theorem input_keeps_other (s : State) (h : s.note = .other) : step s .input = s := by simp [step, h]

def events : List (String × Event) := [("C", .cancel), ("R", .record), ("I", .input), ("E", .error), ("T", .second)]
def noteName : Note → String | .blank => "-" | .cancelled => "c" | .other => "o"
def traces (n : Nat) (s : State) (path notes : String) : List String :=
  match n with
  | 0 => [s!"{path} {notes}"]
  | n+1 => events.flatMap fun (name, e) => let next := step s e; traces n next (path ++ name) (notes ++ noteName next.note)
def main : IO Unit := do
  for line in traces 5 ⟨.blank, 0⟩ "" "" do IO.println line
