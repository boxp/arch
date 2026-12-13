-- 木を起点に、行選択・本文リンク・戻る・閉じるの順序を調べる。
def step (depth : Nat) (op : Char) : Nat :=
  match op with
  | 'T' => 1
  | 'L' => if depth == 0 then 0 else depth + 1
  | 'B' => depth - 1
  | _ => 0

theorem tree_replaces (d : Nat) : step d 'T' = 1 := by rfl
theorem link_pushes (d : Nat) : step (d+1) 'L' = d+2 := by simp [step]
theorem back_one (d : Nat) : step (d+1) 'B' = d := by simp [step]
theorem close_all (d : Nat) : step d 'X' = 0 := by rfl

def replay (s : String) (d n : Nat) : IO Unit := do
  match n with
  | 0 => IO.println s!"{s} {d}"
  | k+1 =>
    for c in (if d == 0 then "T" else "TLBX").toList do
      replay (s.push c) (step d c) k

def main : IO Unit := replay "" 0 5
