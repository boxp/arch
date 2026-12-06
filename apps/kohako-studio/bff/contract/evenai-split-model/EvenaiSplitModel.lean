/-!
# コハコの家: Even AI の会話を家の通常会話と分ける小さなモデル (BOXP-1074)

仕様（Obsidian の Projects/kohako-even-g2/custom-agent-spec.md「家の通常会話と分ける（BOXP-1074）」）から起こした規則。
実装の写しではない。規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean EvenaiSplitModel.lean`
- 出来事の並びの生成: `lean --run EvenaiSplitModel.lean > cases.txt`
-/

/-- 会話: 家（owner）と Even AI。 -/
inductive Conv | home | even
  deriving DecidableEq, Repr

def Conv.other : Conv → Conv
  | .home => .even
  | .even => .home

/-- 会話ごとの状態。denied は「承認を拒否した後も run が続いている」。 -/
inductive St | idle | running | asking | approved | denied
  deriving DecidableEq, Repr

structure World where
  home : St
  even : St
  deriving DecidableEq, Repr

def World.get (w : World) : Conv → St
  | .home => w.home
  | .even => w.even

def World.set (w : World) : Conv → St → World
  | .home, s => { w with home := s }
  | .even, s => { w with even := s }

def init : World := ⟨.idle, .idle⟩

/-- 出来事。submit・approve・deny・cancel は本人の操作、ask・finish は Hermes の出来事。 -/
inductive Ev | submit (c : Conv) | ask (c : Conv) | approve (c : Conv) | deny (c : Conv)
  | finish (c : Conv) | cancel (c : Conv)
  deriving DecidableEq, Repr

/-- 結果。ok 受け付け / busy 1 会話 1 依頼 / running 他方で許可済みの操作が実行中 / stale 承認の対象が無い・食い違う。 -/
inductive Res | ok | busy | running | stale
  deriving DecidableEq, Repr

/-- 出来事 1 つの決まり（仕様の「決まり」1〜5 と状態図）。 -/
def step (w : World) : Ev → World × Res
  | .submit c => if w.get c = .idle then (w.set c .running, .ok) else (w, .busy)
  | .ask c => match w.get c with
    | .running | .denied | .approved => (w.set c .asking, .ok)
    | _ => (w, .ok)
  | .approve c => match w.get c with
    | .asking => if w.get c.other = .approved then (w, .running) else (w.set c .approved, .ok)
    | .approved => (w, .ok)
    | _ => (w, .stale)
  | .deny c => match w.get c with
    | .asking => (w.set c .denied, .ok)
    | .denied => (w, .ok)
    | _ => (w, .stale)
  | .finish c => if w.get c = .idle then (w, .ok) else (w.set c .idle, .ok)
  | .cancel c => (w.set c .idle, .ok)

def run (w : World) : List Ev → World
  | [] => w
  | e :: es => run (step w e).1 es

/-- 決まり (a): 2 つの会話が同時に approved にならない。 -/
def Safe (w : World) : Prop := ¬ (w.home = .approved ∧ w.even = .approved)

theorem safe_init : Safe init := by simp [Safe, init]

theorem safe_step (w : World) (e : Ev) (h : Safe w) : Safe (step w e).1 := by
  cases w with
  | mk a b =>
    cases e <;> rename_i c <;> cases c <;> cases a <;> cases b <;>
      simp_all [Safe, step, World.get, World.set, Conv.other]

theorem safe_run (es : List Ev) : ∀ w, Safe w → Safe (run w es) := by
  induction es with
  | nil => intro w h; exact h
  | cons e es ih => intro w h; exact ih _ (safe_step w e h)

theorem safe_reachable (es : List Ev) : Safe (run init es) := safe_run es init safe_init

/-- 決まり (b): 発言が受け付けられるかは、その会話の状態だけで決まる。 -/
theorem submit_own (w : World) (c : Conv) :
    (step w (.submit c)).2 = .ok ↔ w.get c = .idle := by
  cases w with
  | mk a b => cases c <;> cases a <;> cases b <;> simp [step, World.get, World.set]

/-- (b) の言い換え: 他方の状態だけが違う 2 つの世界で、発言の結果は同じ。 -/
theorem submit_indep (s t u : St) :
    (step ⟨s, t⟩ (.submit .home)).2 = (step ⟨s, u⟩ (.submit .home)).2 ∧
    (step ⟨t, s⟩ (.submit .even)).2 = (step ⟨u, s⟩ (.submit .even)).2 := by
  cases s <;> cases t <;> cases u <;> simp [step, World.get, World.set]

def Ev.conv : Ev → Conv
  | .submit c | .ask c | .approve c | .deny c | .finish c | .cancel c => c

/-- 決まり (c): ある会話の出来事は、他方の会話の状態を変えない。 -/
theorem no_interference (w : World) (e : Ev) :
    (step w e).1.get e.conv.other = w.get e.conv.other := by
  cases w with
  | mk a b =>
    cases e <;> rename_i c <;> cases c <;> cases a <;> cases b <;>
      simp [step, World.get, World.set, Conv.other, Ev.conv]

/-- 決まり (d): 停止は他方の状態に依らず受け付け、その会話を idle にする。 -/
theorem cancel_always (w : World) (c : Conv) :
    (step w (.cancel c)).2 = .ok ∧ (step w (.cancel c)).1.get c = .idle := by
  cases w; cases c <;> simp [step, World.get, World.set]

/-- 決まり (d): 承認待ちの拒否は他方の状態に依らず受け付ける。 -/
theorem deny_asking (w : World) (c : Conv) (h : w.get c = .asking) :
    (step w (.deny c)).2 = .ok := by
  simp [step, h]

/-- 決まり 5: 承認待ちの「一度だけ許可」が断られるのは、他方が許可済み・実行中の時だけ。 -/
theorem approve_refused_iff (w : World) (c : Conv) (h : w.get c = .asking) :
    (step w (.approve c)).2 = .running ↔ w.get c.other = .approved := by
  simp only [step, h]; split <;> simp_all

/-! ## 出来事の並びの生成（実装の照合用） -/

def stName : St → String
  | .idle => "idle" | .running => "running" | .asking => "asking" | .approved => "approved" | .denied => "denied"

def resName : Res → String
  | .ok => "ok" | .busy => "busy" | .running => "running" | .stale => "stale"

def cName : Conv → String | .home => "h" | .even => "e"

def evName : Ev → String
  | .submit c => "S" ++ cName c | .ask c => "Q" ++ cName c | .approve c => "A" ++ cName c
  | .deny c => "D" ++ cName c | .finish c => "F" ++ cName c | .cancel c => "C" ++ cName c

/-- 並びに入れる出来事: Hermes の出来事（ask・finish）は起こりうる時だけ、承認・拒否・停止は依頼がある時だけ。 -/
def enabled (w : World) : List Ev :=
  [Conv.home, Conv.even].foldr (fun c acc =>
    let s := w.get c
    let env := match s with
      | .running | .denied | .approved => [Ev.ask c, Ev.finish c]
      | .asking => [Ev.finish c]
      | .idle => []
    let owner := if s = .idle then [Ev.submit c] else [Ev.submit c, Ev.approve c, Ev.deny c, Ev.cancel c]
    owner ++ env ++ acc) []

partial def gen (depth : Nat) (w : World) (pre : List Ev) (res : List Res) : List String :=
  let here := if pre.isEmpty then [] else
    [String.intercalate "," (pre.map evName) ++ " " ++ String.intercalate "," (res.map resName) ++ " " ++
      stName w.home ++ " " ++ stName w.even]
  if depth = 0 then here
  else here ++ (enabled w).foldr (fun e acc =>
    let (w', r) := step w e
    gen (depth - 1) w' (pre ++ [e]) (res ++ [r]) ++ acc) []

/-- 長さ 4 までは全部。長さ 5〜6 は、許可が断られる（running）結果を含む並びだけ（全部だと 4 万本を超える）。 -/
def main : IO Unit := do
  for line in gen 4 init [] [] do IO.println line
  for line in gen 6 init [] [] do
    let ws := line.splitOn " "
    let n := ((ws.headD "").splitOn ",").length
    if n ≥ 5 && ((ws.getD 1 "").splitOn ",").contains "running" then IO.println line
