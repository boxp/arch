inductive Phase | idle | recording | finalizing deriving DecidableEq, Repr
inductive Event | start | stop | cancel | part | stalePartial | done | staleFinal deriving DecidableEq, Repr
inductive Effect | none | show | clear | append deriving DecidableEq, Repr

def step : Phase → Event → Phase × Effect
 | .idle, .start => (.recording, .none)
 | .recording, .stop => (.finalizing, .clear)
 | _, .cancel => (.idle, .clear)
 | .recording, .part => (.recording, .show)
 | .finalizing, .done => (.idle, .append)
 | s, _ => (s, .none)

theorem stale_partial (s : Phase) : step s .stalePartial = (s, .none) := by cases s <;> rfl
theorem stale_final (s : Phase) : step s .staleFinal = (s, .none) := by cases s <;> rfl
theorem partial_only_recording (s : Phase) (h : (step s .part).2 = .show) : s = .recording := by cases s <;> simp_all [step]
theorem final_only_finalizing (s : Phase) (h : (step s .done).2 = .append) : s = .finalizing := by cases s <;> simp_all [step]

def events : List (String × Event) := [("S", .start), ("T", .stop), ("X", .cancel), ("P", .part), ("p", .stalePartial), ("F", .done), ("f", .staleFinal)]
def phaseName : Phase → String | .idle => "idle" | .recording => "recording" | .finalizing => "finalizing"
def effectName : Effect → String | .none => "none" | .show => "show" | .clear => "clear" | .append => "append"
def traces (n : Nat) (s : Phase) (path effects : String) : List String :=
  match n with
  | 0 => [s!"{path} {effects} {phaseName s}"]
  | n+1 => events.flatMap fun (name, e) => let (next, effect) := step s e; traces n next (path ++ name) (effects ++ effectName effect ++ ",")
def main : IO Unit := do
  for line in traces 4 .idle "" "" do IO.println line
