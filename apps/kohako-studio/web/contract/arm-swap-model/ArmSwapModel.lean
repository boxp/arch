/-!
# 次世代コハコの腕の入替（K7 方式）の状態のモデル (BOXP-1179 段3b)

仕様（Obsidian の Projects/kohako-openamika-ui/nextgen/nextgen-acting-spec.md の R7・R8 と「状態（腕の入替、K7 方式）」）
から起こした規則。実装の写しではない。説明・実装との対応・省いたものは同じディレクトリの README.md。Lean 本体だけを使う。

- 証明の検査:       `lean ArmSwapModel.lean`
- 操作の並びの生成: `lean --run ArmSwapModel.lean > cases.txt`

腕 1 本。半周期 0.125 秒を 2 刻み（1 刻み 1/16 秒）で表す。不透明度は 0・½・1 を 0・1・2 で持つ。
-/

/-- 腕の姿勢（大きな姿勢替えだけを扱うので 3 つで足りる）。 -/
inductive Pose | a | b | c
  deriving DecidableEq, Repr

/-- 半周期の中の位置（0 刻み目・1 刻み目）。 -/
inductive K | k0 | k1
  deriving DecidableEq, Repr

/-- 状態。`down p q k`: 姿勢 p を描きながら薄くしていて、0 になったら q へ飛ばす。`up q k`: q を描きながら濃くしている。 -/
inductive St
  | idle (p : Pose)
  | down (p q : Pose) (k : K)
  | up (q : Pose) (k : K)
  deriving DecidableEq, Repr

inductive Ev
  | req (r : Pose)  -- 大きな姿勢替えの要求
  | tick            -- 1/16 秒
  deriving DecidableEq, Repr

/-- 描く姿勢。 -/
def drawn : St → Pose
  | .idle p => p
  | .down p _ _ => p
  | .up q _ => q

/-- 不透明度（0・1・2 で 0・½・1）。 -/
def opacity : St → Nat
  | .idle _ => 2
  | .down _ _ .k0 => 2
  | .down _ _ .k1 => 1
  | .up _ .k0 => 0
  | .up _ .k1 => 1

/-- 飛ばす先（入替が無ければ今の姿勢）。 -/
def target : St → Pose
  | .idle p => p
  | .down _ q _ => q
  | .up q _ => q

def step : St → Ev → St
  | .idle p, .req r => if r = p then .idle p else .down p r .k0
  | .down p _ k, .req r => .down p r k
  | .up q k, .req r =>
    if r = q then .up q k
    else match k with
      | .k0 => .up r .k0          -- 不透明度 0: その場で替えて上がり直す
      | .k1 => .down q r .k1      -- 不透明度 ½ から下げる
  | .idle p, .tick => .idle p
  | .down p q .k0, .tick => .down p q .k1
  | .down _ q .k1, .tick => .up q .k0
  | .up q .k0, .tick => .up q .k1
  | .up q .k1, .tick => .idle q

def run (s : St) : List Ev → St
  | [] => s
  | e :: es => run (step s e) es

/-- 守ること 1: 描く姿勢が替わるのは不透明度 0 のときだけ（途中の姿勢も、見えたままの跳びも描かない）。 -/
theorem pose_changes_only_at_zero (s : St) (e : Ev) (h : drawn (step s e) ≠ drawn s) :
    opacity (step s e) = 0 := by
  cases s with
  | idle p => cases e with
    | req r => by_cases hr : r = p <;> simp_all [step, drawn]
    | tick => simp_all [step, drawn]
  | down p q k => cases e with
    | req r => simp_all [step, drawn]
    | tick => cases k <;> simp_all [step, drawn, opacity]
  | up q k => cases e with
    | req r => by_cases hr : r = q <;> cases k <;> simp_all [step, drawn, opacity]
    | tick => cases k <;> simp_all [step, drawn]

/-- 守ること 2（要求）: 要求のあと描く姿勢は、前に描いていた姿勢か要求の姿勢のどちらか。 -/
theorem drawn_req (s : St) (r : Pose) : drawn (step s (.req r)) = drawn s ∨ drawn (step s (.req r)) = r := by
  cases s with
  | idle p => by_cases hr : r = p <;> simp_all [step, drawn]
  | down p q k => simp [step, drawn]
  | up q k => by_cases hr : r = q <;> cases k <;> simp_all [step, drawn]

/-- 守ること 2（刻み）: 刻みのあと描く姿勢は、前に描いていた姿勢か飛ばす先のどちらか。 -/
theorem drawn_tick (s : St) : drawn (step s .tick) = drawn s ∨ drawn (step s .tick) = target s := by
  cases s with
  | idle p => simp [step, drawn]
  | down p q k => cases k <;> simp [step, drawn, target]
  | up q k => cases k <;> simp [step, drawn]

/-- 下がり中に来た要求は飛ばす先だけを替える（描いている姿勢と不透明度はそのまま）。 -/
theorem down_retarget (p q r : Pose) (k : K) :
    step (.down p q k) (.req r) = .down p r k := rfl

def ticks4 : List Ev := [.tick, .tick, .tick, .tick]

/-- 守ること 3: どの状態からでも、要求のあと 4 刻み（0.25 秒）で要求の姿勢に止まる。 -/
theorem settles (s : St) (r : Pose) : run s (.req r :: ticks4) = .idle r := by
  cases s with
  | idle p => cases p <;> cases r <;> decide
  | down p q k => cases p <;> cases q <;> cases k <;> cases r <;> decide
  | up q k => cases q <;> cases k <;> cases r <;> decide

theorem run_append (s : St) (xs ys : List Ev) : run s (xs ++ ys) = run (run s xs) ys := by
  induction xs generalizing s with
  | nil => rfl
  | cons e es ih => exact ih (step s e)

/-- 割り込みの順序によらず、最後の要求のあと 4 刻みでその姿勢に止まる。 -/
theorem last_request_wins (s : St) (es : List Ev) (r : Pose) :
    run s (es ++ .req r :: ticks4) = .idle r := by
  rw [run_append]; exact settles _ r

/-! ## 操作の並び（実装照合用）: 止まっている a から、長さ 6 までの並びを全て出す -/

def events : List (String × Ev) := [("A", .req .a), ("B", .req .b), ("C", .req .c), ("t", .tick)]

def poseName : Pose → String
  | .a => "a" | .b => "b" | .c => "c"

/-- 1 行: 並び、各出来事のあとの「描く姿勢:不透明度」、最後の飛ばす先。 -/
partial def walk (depth : Nat) (name res : String) (s : St) : IO Unit := do
  if depth = 0 then return
  for (n, e) in events do
    let s' := step s e
    let name' := if name.isEmpty then n else s!"{name}.{n}"
    let cell := s!"{poseName (drawn s')}:{opacity s'}"
    let res' := if res.isEmpty then cell else s!"{res}.{cell}"
    IO.println s!"{name'} {res'} {poseName (target s')}"
    walk (depth - 1) name' res' s'

def main : IO Unit := walk 6 "" "" (.idle .a)
