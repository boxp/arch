import Std

-- 抽象状態は確保済みの識別子。取消は同じ識別子を全て除く。
def add (xs : List Nat) (id : Nat) : List Nat :=
  if xs.length < 30 ∧ id ∉ xs then xs ++ [id] else xs

def cancel (xs : List Nat) (id : Nat) : List Nat := xs.filter (· != id)

theorem add_bound (xs : List Nat) (id : Nat) (h : xs.length ≤ 30) : (add xs id).length ≤ 30 := by
  unfold add
  split <;> simp_all <;> omega

theorem cancel_bound (xs : List Nat) (id : Nat) (h : xs.length ≤ 30) : (cancel xs id).length ≤ 30 := by
  exact Nat.le_trans (List.length_filter_le _ _) h

theorem cancel_absent (xs : List Nat) (id : Nat) : id ∉ cancel xs id := by
  simp [cancel]

theorem add_full (xs : List Nat) (id : Nat) (h : xs.length ≥ 30) : add xs id = xs := by
  simp [add, Nat.not_lt.mpr h]

-- 小さな識別子空間の全操作列を列挙し、境界も別途通過させる。
def step (xs : List Nat) (op : Nat) : List Nat :=
  if op < 3 then add xs op else cancel xs (op - 3)

def trace (xs : List Nat) : List Nat → List String
  | [] => []
  | op :: rest =>
    let ys := step xs op
    s!"{op}:{String.intercalate "," (ys.map toString)}" :: trace ys rest

def sequences : Nat → List (List Nat)
  | 0 => [[]]
  | n + 1 => (sequences n).flatMap fun xs => (List.range 6).map fun op => xs ++ [op]

def main : IO Unit := do
  for ops in sequences 4 do
    IO.println (String.intercalate ";" (trace [] ops))
