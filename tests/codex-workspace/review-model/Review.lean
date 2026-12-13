inductive State where | draft | resolved | withdrawn deriving DecidableEq, Repr
inductive Action where | edit | resolve | withdraw | reopen | external deriving DecidableEq, Repr
def step (s : State) (a : Action) : State :=
  match s, a with
  | .draft, .resolve => .resolved
  | .draft, .withdraw => .withdrawn
  | .resolved, .reopen => .draft
  | .withdrawn, .reopen => .draft
  | s, _ => s
theorem external_unchanged (s : State) : step s .external = s := by cases s <;> rfl
theorem edit_unchanged (s : State) : step s .edit = s := by cases s <;> rfl
theorem terminal_only_reopens (s : State) (a : Action)
    (h : s = .resolved ∨ s = .withdrawn) (h' : step s a ≠ s) : a = .reopen := by
  cases s <;> cases a <;> simp_all [step]
def states := [State.draft, State.resolved, State.withdrawn]
def actions := [Action.edit, Action.resolve, Action.withdraw, Action.reopen, Action.external]
def main : IO Unit := do
  for s in states do
    for a in actions do
      IO.println s!"{repr s} {repr a} {repr (step s a)}"
