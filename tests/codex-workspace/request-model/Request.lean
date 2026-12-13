inductive Phase where
  | pending | sending | sent | cancelled
  deriving Repr, DecidableEq
inductive Action where
  | claim | release | mark | cancel
  deriving Repr
open Phase Action
def step : Phase → Action → Phase
  | pending, claim => sending
  | pending, cancel => cancelled
  | sending, release => pending
  | sending, mark => sent
  | p, _ => p

theorem final_sent (a : Action) : step sent a = sent := by cases a <;> rfl
theorem final_cancelled (a : Action) : step cancelled a = cancelled := by cases a <;> rfl
theorem only_claim (p : Phase) (a : Action) (h : step p a = sending) :
    p = sending ∨ (p = pending ∧ a = claim) := by
  cases p <;> cases a <;> simp_all [step]

#eval show IO Unit from do
  for p in [pending,sending,sent,cancelled] do
    for a in [claim,release,mark,cancel] do
      IO.println s!"{repr p} {repr a} {repr (step p a)}"
