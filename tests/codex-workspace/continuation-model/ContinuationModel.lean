import Std.Data.HashSet

/-!
# 自動継続の進展と停滞のモデル（BOXP-1200）

仕様の正本: Obsidian vault `Projects/task-board-continuation-policy/spec.md` 6 章（判定順 1〜8）、
7 章（停滞関門）、8 章（停滞レビューの受領）、5 章（本人の入力・依存票の完了）。
票 1 件の数えだけを扱う。区分と外の確認の読み取り（文字列・PR・票の走査）はモデルの外で、
継続 run 1 回を「区分・外の確認・依存票の完了・受領・レビュー保留」の組で表す。
閾値は既定値（無進展 3、無進展と仮説検証 5、外の確認なし 16、レビューで戻す 2 回、関門を通れない 2 回）。
-/

inductive Cls where
  | progress | probe | none
  deriving DecidableEq, Repr

/-- 継続 run 1 回の事実（spec 6 の入力）。 -/
structure Ev where
  cls : Cls
  ext : Bool      -- 外の確認あり（5 章: PR の版・merge・段階・TODO）
  dep : Bool      -- 依存票の完了で再開した run（一区切りが新しくなる）
  receipt : Bool  -- この run で判定する、新しい停滞レビューの受領がある
  hold : Bool     -- 停滞レビューが開いている・done で未受領・走査に失敗
  deriving DecidableEq, Repr

inductive Op where
  | run (id : Nat) (e : Ev)  -- 継続 run の終了処理（同じ id は同じ run）
  | owner                    -- 本人が Blocked から担当を戻す（blocked-retry）
  | wait                     -- Waiting に入る・出る、開始保留、中断（継続 run ではない）
  deriving DecidableEq, Repr

structure St where
  hard : Nat := 0
  soft : Nat := 0
  unv : Nat := 0
  reviews : Nat := 0
  gate : Option Nat := none   -- 関門が開いていれば、通れなかった回数
  stopped : Bool := false     -- stagnation-stop（本人の Blocked）
  lastRun : Option Nat := none
  deriving DecidableEq, Repr

def stallAt : Nat := 3
def probeAt : Nat := 5
def unverifiedAt : Nat := 16
def maxReviews : Nat := 2
def maxMisses : Nat := 2

/-- 関門が開く条件（6 章）。 -/
def gateCond (s : St) : Bool :=
  decide (stallAt ≤ s.hard) || decide (probeAt ≤ s.hard + s.soft) || decide (unverifiedAt ≤ s.unv)

/-- 判定順 2〜4: 区分・外の確認・依存票の完了・受領で数えを更新する。 -/
def countStep (s : St) (e : Ev) : St :=
  let s := match e.cls with
    | .progress => { s with hard := 0, soft := 0 }
    | .probe => { s with soft := s.soft + 1 }
    | .none => { s with hard := s.hard + 1 }
  let s := if e.ext || e.dep then { s with unv := 0 } else { s with unv := s.unv + 1 }
  let s := if e.dep then { s with reviews := 0 } else s
  if e.receipt && decide (s.reviews < maxReviews)
    then { s with hard := 0, soft := 0, unv := 0, gate := none, reviews := s.reviews + 1 } else s

/-- 判定順 5〜7: 関門と停止。 -/
def gateStep (s : St) (hold : Bool) : St :=
  match s.gate with
  | some m =>
    if !gateCond s then { s with gate := none }
    else if hold then s
    else if maxMisses ≤ m + 1 then { s with gate := some (m + 1), stopped := true }
    else { s with gate := some (m + 1) }
  | none =>
    if gateCond s && decide (maxReviews ≤ s.reviews) then { s with stopped := true }
    else if gateCond s then { s with gate := some 0 }
    else s

/-- 継続 run 1 回。止まっている票は run が始まらないので何も変えない。同じ run id は数え直さない。 -/
def runStep (s : St) (i : Nat) (e : Ev) : St :=
  if s.stopped || s.lastRun == some i then s
  else gateStep (countStep { s with lastRun := some i } e) e.hold

def step (s : St) : Op → St
  | .run i e => runStep s i e
  | .owner => { s with hard := 0, soft := 0, unv := 0, reviews := 0, gate := none, stopped := false, lastRun := none }
  | .wait => s

def run (s : St) (ops : List Op) : St := ops.foldl step s

/-! ## 性質 -/

/-- (4) Waiting・開始保留・中断は数えを変えない。 -/
theorem wait_keeps (s : St) : step s .wait = s := rfl

/-- 関門の判定は数えを変えない（数えるのは countStep だけ）。 -/
theorem gateStep_counts (s : St) (h : Bool) :
    (gateStep s h).hard = s.hard ∧ (gateStep s h).soft = s.soft ∧ (gateStep s h).unv = s.unv
    ∧ (gateStep s h).reviews = s.reviews ∧ (gateStep s h).lastRun = s.lastRun := by
  unfold gateStep; split <;> (repeat' split) <;> simp

theorem countStep_lastRun (s : St) (e : Ev) : (countStep s e).lastRun = s.lastRun := by
  cases e with
  | mk c x d r h => cases c <;> cases x <;> cases d <;> cases r <;> simp [countStep] <;> (repeat' split) <;> simp

theorem runStep_seen (t : St) (i : Nat) (e : Ev) (h : t.lastRun = some i) : runStep t i e = t := by
  unfold runStep; simp [h]

/-- (5) 同じ run を 2 回流しても結果は同じ。 -/
theorem same_run_once (s : St) (i : Nat) (e : Ev) :
    step (step s (.run i e)) (.run i e) = step s (.run i e) := by
  simp only [step]
  by_cases h : s.stopped || s.lastRun == some i
  · have : runStep s i e = s := by unfold runStep; simp [h]
    rw [this, this]
  · apply runStep_seen
    have : runStep s i e = gateStep (countStep { s with lastRun := some i } e) e.hold := by
      unfold runStep; simp at h; simp [h]
    rw [this, (gateStep_counts _ _).2.2.2.2, countStep_lastRun]

/-- (1) 進展の記録と外の確認がある run は、関門のない票を停止させず、関門も開かない。 -/
theorem progress_with_check_keeps_going (s : St) (i : Nat) (d r h : Bool)
    (hs : s.stopped = false) (hg : s.gate = none) :
    let t := step s (.run i ⟨.progress, true, d, r, h⟩)
    t.stopped = false ∧ t.gate = none := by
  cases s with
  | mk h0 so u rv g st l =>
    simp only at hs hg; subst hs hg
    simp only [step, runStep]
    split
    · simp
    · cases d <;> cases r <;> simp [countStep, gateStep, gateCond, stallAt, probeAt, unverifiedAt] <;> (repeat' split) <;> simp_all

/-- (1) 新しい run なら、無進展・仮説検証・外の確認なしも 0 になる。 -/
theorem progress_with_check_resets (s : St) (i : Nat) (d r h : Bool)
    (hs : s.stopped = false) (hl : s.lastRun ≠ some i) :
    let t := step s (.run i ⟨.progress, true, d, r, h⟩)
    t.hard = 0 ∧ t.soft = 0 ∧ t.unv = 0 := by
  have hne : ¬ (s.stopped || s.lastRun == some i) = true := by simp [hs, hl]
  simp only [step, runStep]
  rw [ite_eq_right_of_eq_false _ _ (eq_false hne)]
  obtain ⟨a, b, c, -⟩ := gateStep_counts (countStep { s with lastRun := some i } ⟨.progress, true, d, r, h⟩) h
  rw [a, b, c]
  cases d <;> cases r <;> simp [countStep] <;> (repeat' split) <;> simp

/-- (1) の並び版: 進展と外の確認が続く限り、回数がいくつでも停止にならない（初期状態から）。 -/
theorem progress_with_check_never_stops (evs : List (Nat × Bool × Bool × Bool)) :
    let t := run {} (evs.map fun (i, d, r, h) => Op.run i ⟨.progress, true, d, r, h⟩)
    t.stopped = false ∧ t.gate = none := by
  suffices ∀ s : St, s.stopped = false → s.gate = none →
      (run s (evs.map fun (i, d, r, h) => Op.run i ⟨.progress, true, d, r, h⟩)).stopped = false ∧
      (run s (evs.map fun (i, d, r, h) => Op.run i ⟨.progress, true, d, r, h⟩)).gate = none by
    exact this {} rfl rfl
  induction evs with
  | nil => intro s h1 h2; exact ⟨h1, h2⟩
  | cons x xs ih =>
    intro s h1 h2
    obtain ⟨i, d, r, h⟩ := x
    obtain ⟨a, b⟩ := progress_with_check_keeps_going s i d r h h1 h2
    exact ih _ a b

/-- 進展も外の確認も依存票の完了も受領もレビュー保留もない run。 -/
def stuck : Ev := ⟨.none, false, false, false, false⟩

/-- 停止までに残る run の上限（どの状態でも 5 以下）。 -/
def pot (s : St) : Nat :=
  match s.gate with
  | some m => if gateCond s then (if m = 0 then 2 else 1) else 5
  | none => if gateCond s then 3 else 5 - s.hard

theorem pot_le_five (s : St) : pot s ≤ 5 := by
  unfold pot; split <;> (repeat' split) <;> omega

/-- (2) の 1 手: 無進展の run は、止まっていない票を止めるか、残りの上限を必ず減らす。 -/
theorem stuck_progresses (s : St) (i : Nat) (hs : s.stopped = false) (hl : s.lastRun ≠ some i) :
    (runStep s i stuck).stopped = true ∨ pot (runStep s i stuck) < pot s := by
  cases s with
  | mk h0 so u rv g st l =>
    simp only at hs hl; subst hs
    have hb : (l == some i) = false := by simpa using hl
    simp only [runStep, hb, Bool.or_false, Bool.false_eq_true, ite_false, stuck, countStep]
    cases g with
    | none =>
      simp only [gateStep, pot, gateCond, stallAt, probeAt, unverifiedAt, maxReviews]
      by_cases c1 : 3 ≤ h0 + 1 <;> by_cases c2 : 5 ≤ h0 + 1 + so <;> by_cases c3 : 16 ≤ u + 1 <;>
        by_cases c4 : 3 ≤ h0 <;> by_cases c5 : 5 ≤ h0 + so <;> by_cases c6 : 16 ≤ u <;> by_cases c7 : 2 ≤ rv <;>
        simp [c1, c2, c3, c4, c5, c6, c7] <;> omega
    | some m =>
      simp only [gateStep, pot, gateCond, stallAt, probeAt, unverifiedAt, maxMisses]
      by_cases c1 : 3 ≤ h0 + 1 <;> by_cases c2 : 5 ≤ h0 + 1 + so <;> by_cases c3 : 16 ≤ u + 1 <;>
        by_cases c4 : 3 ≤ h0 <;> by_cases c5 : 5 ≤ h0 + so <;> by_cases c6 : 16 ≤ u <;> by_cases c8 : 2 ≤ m + 1 <;>
        by_cases c9 : m = 0 <;> simp [c1, c2, c3, c4, c5, c6, c8, c9] <;> omega

theorem stopped_stays (s : St) (o : Op) (h : s.stopped = true) (ho : o ≠ .owner) : (step s o).stopped = true := by
  cases o with
  | run i e => simp [step, runStep, h]
  | owner => exact absurd rfl ho
  | wait => simpa [step] using h

/-- 番号 i から始まる n 回の無進展の run。 -/
def stuckRuns (i : Nat) : Nat → List Op
  | 0 => []
  | n + 1 => .run i stuck :: stuckRuns (i + 1) n

theorem pot_pos (s : St) : 1 ≤ pot s := by
  cases s with
  | mk h0 so u rv g st l =>
    unfold pot
    cases g with
    | some m => simp only; (repeat' split) <;> omega
    | none =>
      simp only
      split
      · omega
      · rename_i hc
        simp [gateCond, stallAt, probeAt, unverifiedAt] at hc
        have : ¬ (3 ≤ h0) := by intro h; simp [h] at hc
        omega

theorem run_stuck_stopped (n : Nat) : ∀ (s : St) (i : Nat), s.stopped = true → (run s (stuckRuns i n)).stopped = true := by
  induction n with
  | zero => intro s i h; simpa [run, stuckRuns] using h
  | succ n ih =>
    intro s i h
    have := stopped_stays s (.run i stuck) h (by simp)
    exact ih _ _ this

theorem runStep_fresh (s : St) (i : Nat) (e : Ev) (hs : s.stopped = false) (hl : s.lastRun ≠ some i) :
    (runStep s i e).lastRun = some i := by
  have hne : ¬ (s.stopped || s.lastRun == some i) = true := by simp [hs, hl]
  unfold runStep; rw [ite_eq_right_of_eq_false _ _ (eq_false hne), (gateStep_counts _ _).2.2.2.2, countStep_lastRun]

theorem stuck_stops_within_pot (n : Nat) : ∀ (s : St) (i : Nat), (∀ k, s.lastRun ≠ some (i + k)) →
    s.stopped = false → pot s ≤ n → (run s (stuckRuns i n)).stopped = true := by
  induction n with
  | zero => intro s i _ _ hp; have := pot_pos s; omega
  | succ n ih =>
    intro s i hl hs hp
    have h0 := hl 0
    simp only [Nat.add_zero] at h0
    show (run (runStep s i stuck) (stuckRuns (i + 1) n)).stopped = true
    rcases stuck_progresses s i hs h0 with h | h
    · exact run_stuck_stopped n _ _ h
    · cases ht : (runStep s i stuck).stopped
      · apply ih _ _ _ ht (by omega)
        intro k
        rw [runStep_fresh s i stuck hs h0]
        simp; omega
      · exact run_stuck_stopped n _ _ ht

/-- (2) 無進展の run が続けば、止まっていないどの状態からでも 5 回以内に停止に至る
（レビューも外の確認も本人の入力もない場合。レビューで戻せるのは一区切りに 2 回まで: `reviews_bounded`）。 -/
theorem stuck_stops_within_five (s : St) (i : Nat) (hl : ∀ k, s.lastRun ≠ some (i + k)) (hs : s.stopped = false) :
    (run s (stuckRuns i 5)).stopped = true :=
  stuck_stops_within_pot 5 s i hl hs (pot_le_five s)

/-- (3) 1 回の run で戻すのは多くて 1 回で、一区切り（本人の入力・依存票の完了の間）に戻せるのは 2 回まで。 -/
theorem countStep_reviews (s : St) (e : Ev) (h : s.reviews ≤ maxReviews) :
    (countStep s e).reviews ≤ maxReviews ∧ (countStep s e).reviews ≤ s.reviews + 1 := by
  cases e with
  | mk c x d r hh =>
    cases c <;> cases x <;> cases d <;> cases r <;> simp only [countStep] <;> (repeat' split) <;> simp_all <;> omega

theorem reviews_bounded (s : St) (o : Op) (h : s.reviews ≤ maxReviews) : (step s o).reviews ≤ maxReviews := by
  cases o with
  | owner => simp [step]
  | wait => simpa [step] using h
  | run i e =>
    simp only [step, runStep]
    split
    · exact h
    · rw [(gateStep_counts _ _).2.2.2.1]
      exact (countStep_reviews { s with lastRun := some i } e h).1

/-- 受領のない run は戻した回数を増やさない。 -/
theorem no_receipt_no_review (s : St) (i : Nat) (e : Ev) (hr : e.receipt = false) :
    (step s (.run i e)).reviews ≤ s.reviews := by
  simp only [step, runStep]
  split
  · exact Nat.le_refl _
  · rw [(gateStep_counts _ _).2.2.2.1]
    cases e with
    | mk c x d r hh =>
      simp at hr; subst hr
      cases c <;> cases x <;> cases d <;> simp [countStep]

/-! ## 手順の機械生成（再生テスト用） -/

def evs : List (String × Op) :=
  let e (c : Cls) (x d r h : Bool) : Ev := ⟨c, x, d, r, h⟩
  [("P", .run 0 (e .progress false false false false)), ("Px", .run 0 (e .progress true false false false)),
   ("H", .run 0 (e .probe false false false false)), ("Hx", .run 0 (e .probe true false false false)),
   ("N", .run 0 (e .none false false false false)), ("Nx", .run 0 (e .none true false false false)),
   ("Nd", .run 0 (e .none false true false false)), ("Nr", .run 0 (e .none false false true false)),
   ("Pr", .run 0 (e .progress false false true false)), ("Nh", .run 0 (e .none false false false true)),
   ("Hh", .run 0 (e .probe false false false true)), ("O", .owner)]

/-- 手順の i 番目の run には run id i を振る（同じ run の 2 回目は単体テストで見る）。 -/
def withId (i : Nat) : Op → Op
  | .run _ e => .run i e
  | o => o

def obs (s : St) : String :=
  s!"{s.hard}.{s.soft}.{s.unv}.{s.reviews}.{match s.gate with | none => "-" | some m => toString m}.{if s.stopped then "S" else "c"}"

structure Key where
  hard : Nat
  soft : Nat
  unv : Nat
  reviews : Nat
  gate : Option Nat
  stopped : Bool
  deriving DecidableEq, Hashable

/-- 閾値より上の数えは判定に効かないので、同一視では閾値の 1 つ上で止める（生成が有限で終わる）。
手順の各行の観測は飽和させない実際の値。 -/
def key (s : St) : Key :=
  ⟨min s.hard (stallAt + 1), min s.soft (probeAt + 1), min s.unv (unverifiedAt + 1), s.reviews,
   s.gate.map (min · maxMisses), s.stopped⟩

def line (revPath : List (String × Op)) : String :=
  let t := revPath.reverse
  let (_, _, os) := t.foldl (fun (s, i, os) (_, o) => let s' := step s (withId i o); (s', i + 1, obs s' :: os)) (({} : St), 1, [])
  ",".intercalate (t.map (·.1)) ++ "|" ++ ",".intercalate os.reverse

/-- 初期状態から `depth - 1` 手以内で届く全ての状態（`key` で同一視）から、全操作を 1 回ずつ通る手順。 -/
def cover (depth : Nat) : IO Unit := do
  let mut seen : Std.HashSet Key := Std.HashSet.emptyWithCapacity.insert (key {})
  let mut frontier : List (St × Nat × List (String × Op)) := [({}, 1, [])]
  for _ in [0:depth] do
    let mut next : List (St × Nat × List (String × Op)) := []
    for (s, i, p) in frontier do
      for (n, o) in evs do
        let s' := step s (withId i o)
        if seen.contains (key s') then
          IO.println (line ((n, o) :: p))
        else
          seen := seen.insert (key s')
          next := (s', i + 1, (n, o) :: p) :: next
    frontier := next.reverse
  for (_, _, p) in frontier do
    IO.println (line p)

def main (args : List String) : IO Unit := do
  match args with
  | ["cover", n] => cover n.toNat!
  | _ => IO.eprintln "usage: lean --run ContinuationModel.lean cover DEPTH"
