-- BOXP-1367. Each run starts a new epoch. Both observers see the same stop.
inductive Obs where
  | runnerA | runnerB | diffA | diffB
  deriving Repr, DecidableEq, BEq

structure Seen where
  a : Bool
  b : Bool
  deriving DecidableEq

def step (s : Seen) : Obs → Seen
  | .runnerA | .diffA => { s with a := true }
  | .runnerB | .diffB => { s with b := true }

theorem retry (s : Seen) (o : Obs) : step (step s o) o = step s o := by
  cases o <;> rfl

theorem order (s : Seen) (x y : Obs) : step (step s x) y = step (step s y) x := by
  cases x <;> cases y <;> rfl

theorem bothObservers (s : Seen) :
    step s .runnerA = step s .diffA ∧ step s .runnerB = step s .diffB := by
  exact ⟨rfl, rfl⟩

theorem distinct (s : Seen) : step (step s .runnerA) .runnerB = ⟨true, true⟩ := by rfl

def name : Obs → String
  | .runnerA => "runnerA"
  | .runnerB => "runnerB"
  | .diffA => "diffA"
  | .diffB => "diffB"

def emit (s : Seen) (prior : String) : Nat → IO Unit
  | 0 => pure ()
  | n+1 => do
    for o in [Obs.runnerA, .runnerB, .diffA, .diffB] do
      let t := step s o
      let ops := prior ++ name o
      IO.println s!"{ops} {t.a.toNat + t.b.toNat}"
      emit t (ops ++ " ") n

def main : IO Unit := emit ⟨false, false⟩ "" 3
