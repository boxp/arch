/-!
# コハコの家: 頼まれた時刻に一度だけ声をかける、小さなモデル (BOXP-1568)

仕様（Obsidian の Projects/kohako-home-koekake/spec.md「決まり」6・7・8・9・11・12・18）から起こした規則。実装の写しではない。
規則と定理の対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean KoekakeModel.lean`
- 出来事の並びの生成: `lean --run KoekakeModel.lean | gzip -n9 > cases.txt.gz`

時刻は 15 分を 1 とする（0 日目 JST 0 時から）。1 日 = 96、2 時 = 8、9 時 = 36。期限の 30 分 = 2。
-/

structure World where
  now : Nat
  /-- 期間の終わり（この時刻からは何もしない）。 -/
  fin : Nat
  /-- 待っている約束の時刻。頼まれた順。 -/
  items : List Nat
  /-- 登録した回数（変更は数えない）。 -/
  added : Nat
  /-- 画面が受け取って、まだ出していない数。 -/
  held : Nat
  /-- 声をかけた回数。 -/
  shown : Nat
  /-- 最後の登録の発言が、まだ送り直されうる（10 分 = 次の時計まで）。 -/
  sent : Bool
  deriving DecidableEq, Repr

inductive Event
  | tick (n : Nat)
  /-- 今から n 後の時刻で頼む。 -/
  | add (n : Nat)
  /-- 今から n 後の時刻へ変える（どれかは言わない）。 -/
  | move (n : Nat)
  /-- 全部取り消す。 -/
  | cancel
  /-- どれかを言わずに取り消す。 -/
  | cancelOne
  /-- 本人の別の発言。 -/
  | say
  /-- 開いている家が受け取り、そのまま出す。 -/
  | fetch
  /-- 開いている家が受け取るが、まだ出さない（入力中など）。 -/
  | take
  /-- 受け取り済みの 1 件を出す直前に確かめ、通れば出す。 -/
  | put
  /-- 最後に登録した発言が、同じ受付番号で送り直される。 -/
  | again
  | restart
  deriving DecidableEq, Repr

def hour (t : Nat) : Nat := t % 96
def quiet (t : Nat) : Bool := decide (8 ≤ hour t) && decide (hour t < 36)
/-- その時刻の後の、最初の 2 時。 -/
def nextQuiet (t : Nat) : Nat := if hour t < 8 then t / 96 * 96 + 8 else t / 96 * 96 + 104
/-- 期限: 30 分後・次の 2 時・期間の終わりの早い方。この時刻からは出さない。 -/
def expiry (fin t : Nat) : Nat := min (min (t + 2) (nextQuiet t)) fin

/-- 約束できる時刻: これから先で、静音でなく、期間の中。 -/
def okTime (w : World) (t : Nat) : Bool := decide (w.now < t) && !quiet t && decide (t < w.fin)
def canAdd (w : World) (t : Nat) : Bool := okTime w t && !w.items.contains t && decide (w.items.length < 3)
def canMove (w : World) (t : Nat) : Bool := decide (w.items.length = 1) && okTime w t && !w.items.contains t
def due (w : World) (t : Nat) : Bool := decide (t ≤ w.now) && decide (w.now < expiry w.fin t)
def alive (fin now t : Nat) : Bool := decide (now < expiry fin t)

/-- 今出す約束（一番早い時刻）。 -/
def pick (w : World) : Option Nat := (w.items.filter (due w)).min?

def step (w : World) : Event → World
  | .tick n => { w with now := w.now + n, items := w.items.filter (alive w.fin (w.now + n)), held := 0, sent := false }
  | .add n => if canAdd w (w.now + n) then { w with items := w.items ++ [w.now + n], added := w.added + 1, sent := true }
      else { w with sent := false }
  | .move n => if canMove w (w.now + n) then { w with items := [w.now + n] } else w
  | .cancel => { w with items := [], held := 0 }
  | .cancelOne => if w.items.length = 1 then { w with items := [], held := 0 } else { w with held := 0 }
  | .say => w
  | .fetch => match pick w with
    | some t => { w with items := w.items.erase t, shown := w.shown + 1 }
    | none => w
  | .take => match pick w with
    | some t => { w with items := w.items.erase t, held := w.held + 1 }
    | none => w
  | .put => if 0 < w.held then { w with held := w.held - 1, shown := w.shown + 1 } else w
  | .again => w
  | .restart => w

/-- 外から見える結果: 登録した / 変えた / 消した / 声をかけた。 -/
def result (w : World) : Event → Bool
  | .add n => canAdd w (w.now + n)
  | .move n => canMove w (w.now + n)
  | .cancel => !w.items.isEmpty
  | .cancelOne => decide (w.items.length = 1)
  | .fetch => (pick w).isSome
  | .take => (pick w).isSome
  | .put => decide (0 < w.held)
  | _ => false

/-! ## 性質 -/

/-- どの並びでも保たれること。 -/
structure Safe (w : World) : Prop where
  /-- 決まり 6・7: 静音や期間の外の約束は無い。 -/
  times : ∀ t ∈ w.items, quiet t = false ∧ t < w.fin
  /-- 決まり 11: 声をかけた回数・受け取り済み・待っている数の合計は、登録した回数を超えない（1 つの登録で二度は出さない）。 -/
  once : w.shown + w.held + w.items.length ≤ w.added
  /-- 決まり 7: 3 件まで。 -/
  cap : w.items.length ≤ 3

def init (now fin : Nat) : World := { now := now, fin := fin, items := [], added := 0, held := 0, shown := 0, sent := false }

theorem safe_init (n f : Nat) : Safe (init n f) := by constructor <;> simp [init]

theorem pick_mem (w : World) (t : Nat) (h : pick w = some t) : t ∈ w.items ∧ due w t = true := by
  have := List.min?_mem h
  simpa [List.mem_filter] using this

theorem okTime_spec (w : World) (t : Nat) (h : okTime w t = true) : w.now < t ∧ quiet t = false ∧ t < w.fin := by
  simp [okTime] at h; exact ⟨h.1.1, h.1.2, h.2⟩

theorem safe_step (w : World) (e : Event) (hi : Safe w) : Safe (step w e) := by
  obtain ⟨h1, h2, h3⟩ := hi
  cases e with
  | tick n =>
    have hl := List.length_filter_le (alive w.fin (w.now + n)) w.items
    refine ⟨fun t ht => h1 t (List.mem_filter.mp ht).1, ?_, ?_⟩ <;> simp only [step] <;> omega
  | add n =>
    simp only [step]
    split
    · rename_i hc
      simp only [canAdd, Bool.and_eq_true, decide_eq_true_eq] at hc
      have ho := okTime_spec _ _ hc.1.1
      refine ⟨fun t ht => ?_, ?_, ?_⟩
      · rcases List.mem_append.mp ht with h | h
        · exact h1 t h
        · rw [List.mem_singleton.mp h]; exact ho.2
      · simp; omega
      · simp; omega
    · exact ⟨h1, h2, h3⟩
  | move n =>
    simp only [step]
    split
    · rename_i hc
      simp only [canMove, Bool.and_eq_true, decide_eq_true_eq] at hc
      have ho := okTime_spec _ _ hc.1.2
      refine ⟨fun t ht => ?_, ?_, by simp⟩
      · rw [List.mem_singleton.mp ht]; exact ho.2
      · simp; omega
    · exact ⟨h1, h2, h3⟩
  | cancel => exact ⟨by simp [step], by simp [step]; omega, by simp [step]⟩
  | cancelOne =>
    simp only [step]
    split
    · exact ⟨by simp, by simp; omega, by simp⟩
    · exact ⟨h1, by simp; omega, h3⟩
  | say => exact ⟨h1, h2, h3⟩
  | restart => exact ⟨h1, h2, h3⟩
  | again => exact ⟨h1, h2, h3⟩
  | put =>
    simp only [step]
    split
    · exact ⟨h1, by simp only; omega, h3⟩
    · exact ⟨h1, h2, h3⟩
  | take =>
    simp only [step]
    split
    · rename_i t hp
      have hm := (pick_mem w t hp).1
      have hl := List.length_erase_of_mem hm
      have hpos := List.length_pos_of_mem hm
      refine ⟨fun x hx => h1 x (List.mem_of_mem_erase hx), ?_, ?_⟩ <;> simp only [hl] <;> omega
    · exact ⟨h1, h2, h3⟩
  | fetch =>
    simp only [step]
    split
    · rename_i t hp
      have hm := (pick_mem w t hp).1
      have hl := List.length_erase_of_mem hm
      have hpos := List.length_pos_of_mem hm
      refine ⟨fun x hx => h1 x (List.mem_of_mem_erase hx), ?_, ?_⟩ <;> simp only [hl] <;> omega
    · exact ⟨h1, h2, h3⟩

def run (w : World) (es : List Event) : World := es.foldl step w

theorem safe_run (w : World) (es : List Event) (h : Safe w) : Safe (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (safe_step w e h)

/-- 決まり 11: どの順で何が起きても、声をかけた回数は登録した回数を超えない。 -/
theorem shown_le_added (n f : Nat) (es : List Event) : (run (init n f) es).shown ≤ (run (init n f) es).added := by
  have := (safe_run _ es (safe_init n f)).once; omega

/-- 決まり 6・7: 登録も変更も、これから先の、静音でない、期間の中の時刻だけ。 -/
theorem add_needs (w : World) (n : Nat) (h : result w (.add n) = true ∨ result w (.move n) = true) :
    0 < n ∧ quiet (w.now + n) = false ∧ w.now + n < w.fin := by
  rcases h with h | h
  · simp only [result, canAdd, Bool.and_eq_true] at h
    have := okTime_spec _ _ h.1.1; exact ⟨by omega, this.2⟩
  · simp only [result, canMove, Bool.and_eq_true] at h
    have := okTime_spec _ _ h.1.2; exact ⟨by omega, this.2⟩

/-- 静音でない時刻から次の 2 時までは、静音でない。 -/
theorem not_quiet_until (t n : Nat) (hq : quiet t = false) (h1 : t ≤ n) (h2 : n < nextQuiet t) : quiet n = false := by
  have hq' : t % 96 < 8 ∨ 36 ≤ t % 96 := by
    unfold quiet hour at hq
    rw [Bool.and_eq_false_iff] at hq
    rcases hq with h | h <;> have := of_decide_eq_false h <;> omega
  have hn : n % 96 < 8 ∨ 36 ≤ n % 96 := by
    unfold nextQuiet hour at h2
    split at h2 <;> omega
  unfold quiet hour
  rw [Bool.and_eq_false_iff]
  rcases hn with h | h
  · exact .inl (decide_eq_false (by omega))
  · exact .inr (decide_eq_false (by omega))

/-- 決まり 6・11: 声をかけるのは、約束の時刻から 30 分以内で、静音でなく、期間の中の時だけ。 -/
theorem fetch_needs (w : World) (hi : Safe w) (h : result w .fetch = true) :
    ∃ t ∈ w.items, t ≤ w.now ∧ w.now < t + 2 ∧ quiet w.now = false ∧ w.now < w.fin := by
  simp only [result, Option.isSome_iff_exists] at h
  obtain ⟨t, hp⟩ := h
  obtain ⟨hm, hd⟩ := pick_mem w t hp
  simp only [due, expiry, Bool.and_eq_true, decide_eq_true_eq, Nat.lt_min] at hd
  exact ⟨t, hm, hd.1, by omega, not_quiet_until t _ (hi.times t hm).1 hd.1 (by omega), by omega⟩

/-- 決まり 9: 取り消したら、次に頼まれるまで何も出ない（時計・別の発言・再起動・変更では戻らない）。 -/
theorem cancelled_stays (w : World) (es : List Event) (h : ∀ e ∈ es, ∀ n, e ≠ .add n) :
    result (run (step w .cancel) es) .fetch = false ∧ result (run (step w .cancel) es) .put = false := by
  have key : ∀ (es : List Event) (v : World), v.items = [] ∧ v.held = 0 → (∀ e ∈ es, ∀ n, e ≠ .add n) →
      (run v es).items = [] ∧ (run v es).held = 0 := by
    intro es
    induction es with
    | nil => intro v hv _; exact hv
    | cons e es ih =>
      intro v hv he
      refine ih _ ?_ (fun x hx => he x (List.mem_cons_of_mem _ hx))
      have := he e List.mem_cons_self
      cases e <;> simp_all [step, canMove, pick]
  have := key es (step w .cancel) ⟨rfl, rfl⟩ h
  simp [result, pick, this]

/-- 決まり 9・12: どの言い方の取消でも、受け取り済みの声かけは出ない。 -/
theorem cancel_drops_held (w : World) :
    result (step w .cancel) .put = false ∧ result (step w .cancelOne) .put = false := by
  constructor
  · simp [result, step]
  · simp only [result, step]; split <;> simp

/-- 決まり 12: 受け取ったまま 10 分（モデルでは次の時計）を過ぎたら出ない。 -/
theorem held_expires (w : World) (n : Nat) : result (step w (.tick n)) .put = false := by simp [result, step]

/-- 決まり 18: 送り直しでは何も変わらない。 -/
theorem again_keeps (w : World) : step w .again = w := rfl

/-- 決まり 8: 変更したら新しい時刻だけが残る。変えられなければ元のまま。 -/
theorem move_replaces (w : World) (n : Nat) :
    (result w (.move n) = true → (step w (.move n)).items = [w.now + n]) ∧
      (result w (.move n) = false → step w (.move n) = w) := by
  constructor <;> intro h <;> simp only [result] at h <;> simp [step, h]

/-- 決まり 8・9: 2 件以上ある時、どれか言わない変更・取消では何も変わらない。 -/
theorem ambiguous_keeps (w : World) (n : Nat) (h : 2 ≤ w.items.length) :
    step w (.move n) = w ∧ (step w .cancelOne).items = w.items := by
  have : ¬ w.items.length = 1 := by omega
  simp [step, canMove, this]

/-- 決まり 7: 同じ時刻の 2 件目は登録しない。 -/
theorem no_duplicate (w : World) (n : Nat) (h : w.now + n ∈ w.items) :
    (step w (.add n)).items = w.items ∧ (step w (.add n)).added = w.added := by
  simp [step, canAdd, h]

/-- 決まり 7: 期間が終わったら、登録も声かけもない。 -/
theorem period_end (w : World) (n : Nat) (h : w.fin ≤ w.now) :
    result w (.add n) = false ∧ result w .fetch = false := by
  constructor
  · have : ¬ w.now + n < w.fin := by omega
    simp [result, canAdd, okTime, this]
  · cases hp : pick w with
    | none => simp [result, hp]
    | some t =>
      have := (pick_mem w t hp).2
      simp only [due, expiry, Bool.and_eq_true, decide_eq_true_eq, Nat.lt_min] at this
      omega

/-! ## 出来事の並び（実装照合用） -/

def events : List (Char × Event) :=
  [('a', .tick 1), ('b', .tick 4), ('c', .tick 32), ('P', .add 1), ('Q', .add 4), ('L', .add 32),
   ('V', .move 2), ('W', .move 36), ('C', .cancel), ('D', .cancelOne), ('Z', .say), ('F', .fetch), ('R', .restart),
   ('T', .take), ('S', .put), ('A', .again)]

def eventOf (c : Char) : Event := ((events.find? (·.1 = c)).map (·.2)).getD .restart

/-- 何も待っていない時の別の発言・再起動は省く。 -/
def allowed (w : World) : Event → Bool
  | .say => !w.items.isEmpty || decide (0 < w.held)
  | .restart => !w.items.isEmpty || decide (0 < w.held) || w.sent
  | .take => (pick w).isSome
  | .put => decide (0 < w.held)
  | .again => w.sent
  | _ => true

def bit (b : Bool) : String := if b then "1" else "0"

/-- 1 行: 始まり、期間の終わり、並び、最後の出来事の結果、今、待っている約束の時刻（早い順）、声をかけた回数。 -/
def line (n f : Nat) (name : String) (r : Bool) (w : World) : String :=
  let ts := w.items.mergeSort (· ≤ ·)
  s!"{n} {f} {name} {bit r} {w.now} {if ts.isEmpty then "-" else ",".intercalate (ts.map toString)} {w.shown}"

partial def walk (n f depth : Nat) (name : String) (w : World) : IO Unit := do
  if depth = 0 then return
  for (c, e) in events do
    if allowed w e then
      let w' := step w e
      IO.println (line n f (name.push c) (result w e) w')
      walk n f (depth - 1) (name.push c) w'

def walkFrom (n f depth : Nat) (seq : String) : IO Unit :=
  walk n f depth seq (seq.toList.foldl (fun w c => step w (eventOf c)) (init n f))

def main : IO Unit := do
  -- 0 日目 13 時、期間の終わりは 7 日目 9 時。何も無い所から。
  walkFrom 52 708 4 ""
  -- 15 分後と 1 時間後の 2 件がある所から。
  walkFrom 52 708 4 "PQ"
  -- 15 分後の約束を、時刻が来て画面が受け取った所から（もう 1 件は 1 時間後）。
  walkFrom 52 708 4 "PQaT"
  -- 夜 1 時 15 分（静音の 2 時の手前）から。
  walkFrom 101 708 4 ""
  -- 朝 8 時 45 分（静音の終わりの手前）から。
  walkFrom 131 708 3 ""
  -- 期間の終わりの 1 時間前から。
  walkFrom 740 744 4 ""
