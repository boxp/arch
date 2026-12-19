/-!
# コハコの家: 自分から話しかける試行の小さなモデル (BOXP-1326)

仕様（Obsidian の Projects/kohako-home-proactive-talk/spec.md「決まり」1・5・6・9・11・15 と 4）から起こした規則。実装の写しではない。
規則と定理の対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean TalkModel.lean`
- 出来事の並びの生成: `lean --run TalkModel.lean | gzip -n9 > cases.txt.gz`

時刻は 30 分を 1 とする（0 日目 JST 0 時から）。1 日 = 48、2 時 = 4、9 時 = 18、10 時 = 20、21 時 = 42。
-/

structure World where
  now : Nat
  /-- 試行の開始。 -/
  start : Nat
  stopped : Bool
  /-- 本人の最後の発言。 -/
  last : Option Nat
  /-- 材料になる最後の発言（拒否・停止・再開の発言は材料にしない）。 -/
  src : Option Nat
  /-- 記録拒否で材料から除く範囲の終わり（その日の終わり）。 -/
  cut : Nat
  /-- 控えがある。 -/
  held : Bool
  /-- 最後に判定した日。 -/
  judged : Option Nat
  /-- 返事を待っている判定を渡した時刻。 -/
  issued : Option Nat
  /-- 待ちの期限（この時刻からは出さない）。 -/
  pending : Option Nat
  /-- 最後に出した時刻。 -/
  shown : Option Nat
  deriving DecidableEq, Repr

inductive Event
  | tick (n : Nat)
  /-- 本人の普通の発言。 -/
  | msg
  /-- 本人の記録・再言及の拒否。 -/
  | refuse
  | stop
  | resume
  /-- 中継が材料を取りに来る。 -/
  | judge
  /-- 判定の返事「話しかける」「控える」。 -/
  | talk
  | hold
  /-- 開いている家が受け取りに来る。 -/
  | fetch
  | restart
  deriving DecidableEq, Repr

def day (t : Nat) : Nat := t / 48
def hour (t : Nat) : Nat := t % 48
def quiet (t : Nat) : Bool := decide (4 ≤ hour t) && decide (hour t < 18)
def judgeTime (t : Nat) : Bool := decide (20 ≤ hour t) && decide (hour t < 42)
def inPeriod (w : World) : Bool := decide (w.start ≤ w.now) && decide (w.now < w.start + 336)
/-- 本人の最後の発言から 30 分以上。 -/
def idle (w : World) : Bool := match w.last with | none => true | some t => decide (t + 1 ≤ w.now)
def material (w : World) : Bool :=
  match w.src with | none => false | some t => decide (w.cut ≤ t) && decide (w.now < t + 48)
def shownToday (w : World) : Bool := match w.shown with | none => false | some t => decide (day t = day w.now)
def judgedToday (w : World) : Bool := match w.judged with | none => false | some d => decide (d = day w.now)
def farFromShown (w : World) : Bool := match w.shown with | none => true | some t => decide (t + 12 ≤ w.now)
def live (w : World) : Bool := match w.pending with | none => false | some e => decide (w.now < e)

/-- 門 1。 -/
def canJudge (w : World) : Bool :=
  inPeriod w && !w.stopped && judgeTime w.now && !judgedToday w && !shownToday w && farFromShown w &&
    !live w && idle w && (material w || w.held)

/-- 門 2。 -/
def canShow (w : World) : Bool :=
  inPeriod w && !w.stopped && !quiet w.now && !shownToday w && farFromShown w && live w && idle w

/-- 待ちの期限: 12 時間か、次の 2 時の早い方。 -/
def expiry (t : Nat) : Nat := min (t + 24) (day t * 48 + 52)

/-- 返事を受け取れる（判定を渡したのと同じ時刻で、止まっていない）。 -/
def answerable (w : World) : Bool :=
  !w.stopped && inPeriod w && decide (w.issued = some w.now)

/-- 判定の間に本人が話していない（話したら idle でなくなる）。 -/
def canTalk (w : World) : Bool := answerable w && idle w

def step (w : World) : Event → World
  | .tick n => { w with now := w.now + n }
  | .msg => { w with last := some w.now, src := some w.now, pending := none }
  | .refuse => { w with last := some w.now, cut := day w.now * 48 + 48, held := false, pending := none, issued := none }
  | .stop => { w with last := some w.now, stopped := true, held := false, pending := none, issued := none }
  | .resume => { w with last := some w.now, stopped := false, pending := none }
  | .judge => if canJudge w then { w with judged := some (day w.now), issued := some w.now, pending := none } else w
  | .talk => if canTalk w then { w with pending := some (expiry w.now), issued := none }
             else { w with issued := none }
  | .hold => if answerable w then { w with held := true, issued := none } else { w with issued := none }
  | .fetch => if canShow w then { w with shown := some w.now, pending := none } else w
  | .restart => { w with issued := none }

/-- 外から見える結果: 材料を渡した / 文を出した / 受け取った。 -/
def result (w : World) : Event → Bool
  | .judge => canJudge w
  | .fetch => canShow w
  | .talk => canTalk w
  | .hold => answerable w
  | _ => false

/-! ## 性質 -/

/-- 規則 9: 出すのは、期間内・停止なし・静音の外・その日 1 回目・前から 6 時間以上・期限内・本人の発言から 30 分以上の時だけ。 -/
theorem show_needs (w : World) (h : result w .fetch = true) :
    w.start ≤ w.now ∧ w.now < w.start + 336 ∧ w.stopped = false ∧ ¬(4 ≤ hour w.now ∧ hour w.now < 18) ∧
      (∀ t, w.shown = some t → day t ≠ day w.now ∧ t + 12 ≤ w.now) ∧
      (∃ e, w.pending = some e ∧ w.now < e) ∧ (∀ t, w.last = some t → t + 1 ≤ w.now) := by
  obtain ⟨now, start, stopped, last, src, cut, held, judged, issued, pending, shown⟩ := w
  cases shown <;> cases last <;> cases pending <;>
    simp [result, canShow, inPeriod, quiet, shownToday, farFromShown, live, idle] at h ⊢ <;> grind

/-- 規則 9: 出したら、その日はもう出さない（時計が同じ日の間、ほかに何が起きても）。 -/
theorem no_second_show (w : World) (t : Nat) (hs : w.shown = some t) (hd : day t = day w.now) :
    result w .fetch = false := by
  simp [result, canShow, shownToday, hs, hd]

/-- 出した時刻は `fetch` だけが変える。 -/
theorem shown_only_fetch (w : World) (e : Event) (h : e ≠ .fetch) : (step w e).shown = w.shown := by
  cases e <;> simp [step] at h ⊢ <;> split <;> rfl

/-- 規則 5: 判定は 1 日 1 回。渡した後は、同じ日に渡さない。 -/
theorem no_second_judge (w : World) (h : w.judged = some (day w.now)) : result w .judge = false := by
  simp [result, canJudge, judgedToday, h]

theorem judge_records (w : World) (h : result w .judge = true) :
    (step w .judge).judged = some (day w.now) := by
  simp only [result] at h
  simp [step, h]

/-- 判定した日は `judge` だけが変える（再起動でも消えない）。 -/
theorem judged_only_judge (w : World) (e : Event) (h : e ≠ .judge) : (step w e).judged = w.judged := by
  cases e <;> simp [step] at h ⊢ <;> split <;> rfl

/-- 規則 1: 期間の外では判定も出すこともない。開始は何が起きても変わらない。 -/
theorem period_end (w : World) (h : w.start + 336 ≤ w.now) :
    result w .judge = false ∧ result w .fetch = false := by
  have : ¬ w.now < w.start + 336 := by omega
  simp [result, canJudge, canShow, inPeriod, this]

theorem start_fixed (w : World) (e : Event) : (step w e).start = w.start := by
  cases e <;> simp [step] <;> split <;> rfl

/-- 規則 11: 本人の発言（どの種類でも）で待ちは無くなる。 -/
theorem speech_drops (w : World) (e : Event) (h : e = .msg ∨ e = .refuse ∨ e = .stop ∨ e = .resume) :
    (step w e).pending = none := by
  rcases h with h | h | h | h <;> subst h <;> rfl

/-- 規則 6: 判定の間に本人が話したら、その返事では話しかけない。 -/
theorem spoke_no_talk (w : World) (h : w.last = some w.now) : result w .talk = false := by
  simp [result, canTalk, idle, h]

/-- どの並びでも保たれること。 -/
structure Safe (w : World) : Prop where
  /-- 規則 15: 止まっている間、待ちも控えも返事待ちも無い。 -/
  stopped_empty : w.stopped = true → w.pending = none ∧ w.held = false ∧ w.issued = none
  /-- 規則 4: 拒否した日が終わるまで、待ちも控えも返事待ちも無い。 -/
  refused_empty : w.now < w.cut → w.pending = none ∧ w.held = false ∧ w.issued = none
  /-- 過去の発言だけを持つ。 -/
  src_past : ∀ t, w.src = some t → t ≤ w.now

def init (start : Nat) : World :=
  { now := start, start := start, stopped := false, last := none, src := none, cut := 0, held := false,
    judged := none, issued := none, pending := none, shown := none }

theorem safe_init (s : Nat) : Safe (init s) := by
  constructor <;> simp [init]

theorem safe_step (w : World) (e : Event) (hi : Safe w) : Safe (step w e) := by
  obtain ⟨h1, h2, h3⟩ := hi
  cases e with
  | tick n =>
    refine ⟨h1, fun h => h2 ?_, fun t ht => ?_⟩
    · simp only [step] at h; omega
    · have := h3 t ht; simp only [step]; omega
  | msg =>
    refine ⟨fun h => ⟨rfl, (h1 h).2⟩, fun h => ⟨rfl, (h2 h).2⟩, fun t ht => ?_⟩
    simp [step] at ht ⊢; omega
  | refuse => exact ⟨fun _ => ⟨rfl, rfl, rfl⟩, fun _ => ⟨rfl, rfl, rfl⟩, h3⟩
  | stop => exact ⟨fun _ => ⟨rfl, rfl, rfl⟩, fun _ => ⟨rfl, rfl, rfl⟩, h3⟩
  | resume => exact ⟨fun h => by simp [step] at h, fun h => ⟨rfl, (h2 h).2⟩, h3⟩
  | judge =>
    simp only [step]
    split
    · rename_i hc
      refine ⟨fun h => ?_, fun h => ?_, h3⟩
      · simp [canJudge] at hc
        simp at h; simp_all
      · exfalso
        simp only at h
        have hh := (h2 h).2.1
        simp only [canJudge, hh, Bool.or_false, Bool.and_eq_true] at hc
        have hm := hc.2
        unfold material at hm
        split at hm
        · simp at hm
        · rename_i t ht
          have := h3 t ht
          simp at hm; omega
    · exact ⟨h1, h2, h3⟩
  | talk =>
    simp only [step]
    split
    · rename_i hc
      simp [canTalk, answerable] at hc
      refine ⟨fun h => ?_, fun h => ?_, h3⟩
      · simp at h; simp_all
      · have := (h2 h).2.2; simp_all
    · exact ⟨fun h => ⟨(h1 h).1, (h1 h).2.1, rfl⟩, fun h => ⟨(h2 h).1, (h2 h).2.1, rfl⟩, h3⟩
  | hold =>
    simp only [step]
    split
    · rename_i hc
      simp [answerable] at hc
      refine ⟨fun h => ?_, fun h => ?_, h3⟩
      · simp at h; simp_all
      · have := (h2 h).2.2; simp_all
    · exact ⟨fun h => ⟨(h1 h).1, (h1 h).2.1, rfl⟩, fun h => ⟨(h2 h).1, (h2 h).2.1, rfl⟩, h3⟩
  | fetch =>
    simp only [step]
    split
    · exact ⟨fun h => ⟨rfl, (h1 h).2⟩, fun h => ⟨rfl, (h2 h).2⟩, h3⟩
    · exact ⟨h1, h2, h3⟩
  | restart =>
    exact ⟨fun h => ⟨(h1 h).1, (h1 h).2.1, rfl⟩, fun h => ⟨(h2 h).1, (h2 h).2.1, rfl⟩, h3⟩

/-- 規則 4: 拒否した日のうちは、その後に普通の発言があっても判定しない。 -/
theorem refused_no_judge (w : World) (hi : Safe w) (h : w.now < w.cut) : result w .judge = false := by
  have hh := (hi.refused_empty h).2.1
  have hm : material w = false := by
    unfold material
    split
    · rfl
    · rename_i t ht
      have := hi.src_past t ht
      have : ¬ w.cut ≤ t := by omega
      simp [this]
  simp [result, canJudge, hh, hm]

/-! ## 出来事の並び（実装照合用） -/

def events : List (Char × Event) :=
  [('a', .tick 1), ('b', .tick 8), ('c', .tick 24), ('M', .msg), ('X', .refuse), ('S', .stop), ('U', .resume),
   ('J', .judge), ('T', .talk), ('H', .hold), ('F', .fetch), ('R', .restart)]

def eventOf (c : Char) : Event := ((events.find? (·.1 = c)).map (·.2)).getD .restart

/-- 意味のある所だけに絞る: 再開は停止中だけ、返事・再起動は返事待ちの時だけ、停止は停止していない時だけ。 -/
def allowed (w : World) : Event → Bool
  | .resume => w.stopped
  | .stop => !w.stopped
  | .talk | .hold | .restart => w.issued.isSome
  | _ => true

def bit (b : Bool) : String := if b then "1" else "0"
def opt : Option Nat → String | none => "-" | some n => toString n

/-- 1 行: 開始、並び、最後の出来事の結果、今、停止、控え、判定した日、待ちの期限、最後に出した時刻。 -/
def line (s : Nat) (name : String) (r : Bool) (w : World) : String :=
  s!"{s} {name} {bit r} {w.now} {bit w.stopped} {bit w.held} {opt w.judged} {opt w.pending} {opt w.shown}"

partial def walk (s depth : Nat) (name : String) (w : World) : IO Unit := do
  if depth = 0 then return
  for (c, e) in events do
    if allowed w e then
      let w' := step w e
      IO.println (line s (name.push c) (result w e) w')
      walk s (depth - 1) (name.push c) w'

def walkFrom (s depth : Nat) (seq : String) : IO Unit :=
  walk s depth seq (seq.toList.foldl (fun w c => step w (eventOf c)) (init s))

def main : IO Unit := do
  -- 1 日目 9 時に開始し、10 時に材料がある所から。
  walkFrom 18 5 "Maa"
  -- 19 時 30 分に判定して「話しかける」の後、夜の所から（静音・日またぎ・次の日の 1 回）。
  walkFrom 18 4 "MbbaaaaaJTb"
  -- 控えだけがある翌日の朝から（材料は 24 時間で消える）。
  walkFrom 18 4 "MaaJHcc"
  -- 15 時に開始した時の、終わり（7 日後の 15 時）の手前 13 時 30 分から。
  let near := String.ofList (List.replicate 12 'c') ++ "Mcbbaaaaa"
  walkFrom 30 4 near
  -- 同じ所で判定して「話しかける」の後、期間の終わりをまたぐ。
  walkFrom 30 4 (near ++ "JT")
