/-!
# コハコの家: 自分から話しかける試行の小さなモデル (BOXP-1326、夕方の判定は BOXP-1474)

仕様（Obsidian の Projects/kohako-home-proactive-talk/spec.md「決まり」1・5・6・9・11・15 と 4）から起こした規則。実装の写しではない。
規則と定理の対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean TalkModel.lean`
- 出来事の並びの生成: `lean --run TalkModel.lean | gzip -n9 > cases.txt.gz`

時刻は 30 分を 1 とする（0 日目 JST 0 時から）。1 日 = 48、2 時 = 4、9 時 = 18、10 時 = 20、17 時 = 34、21 時 = 42。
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
  /-- 最後に通常の判定をした時刻。 -/
  judged : Option Nat
  /-- 最後に夕方の判定をした時刻。 -/
  evening : Option Nat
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
def eveningTime (t : Nat) : Bool := decide (34 ≤ hour t) && decide (hour t < 42)
def inPeriod (w : World) : Bool := decide (w.start ≤ w.now) && decide (w.now < w.start + 144)
/-- 本人の最後の発言から 30 分以上。 -/
def idle (w : World) : Bool := match w.last with | none => true | some t => decide (t + 1 ≤ w.now)
def material (w : World) : Bool :=
  match w.src with | none => false | some t => decide (w.cut ≤ t) && decide (w.now < t + 48)
/-- その時刻が今日か。 -/
def today (w : World) : Option Nat → Bool | none => false | some t => decide (day t = day w.now)
def shownToday (w : World) : Bool := today w w.shown
/-- 今日の通常の判定から 2 時間以上。 -/
def judgedBefore (w : World) : Bool :=
  match w.judged with | none => false | some t => decide (day t = day w.now) && decide (t + 4 ≤ w.now)
def farFromShown (w : World) : Bool := match w.shown with | none => true | some t => decide (t + 12 ≤ w.now)
def live (w : World) : Bool := match w.pending with | none => false | some e => decide (w.now < e)

/-- 門 1 のうち、通常と夕方で同じ所。 -/
def canAsk (w : World) : Bool :=
  inPeriod w && !w.stopped && !shownToday w && farFromShown w && !live w && idle w

/-- 門 1: 通常の判定。 -/
def canNormal (w : World) : Bool :=
  canAsk w && judgeTime w.now && !today w w.judged && (material w || w.held)

/-- 門 1: 夕方の判定。控えがある時だけ。 -/
def canEvening (w : World) : Bool :=
  canAsk w && eveningTime w.now && judgedBefore w && !today w w.evening && w.held

def canJudge (w : World) : Bool := canNormal w || canEvening w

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
  | .judge =>
    if canNormal w then { w with judged := some w.now, issued := some w.now, pending := none }
    else if canEvening w then { w with evening := some w.now, issued := some w.now, pending := none }
    else w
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
    w.start ≤ w.now ∧ w.now < w.start + 144 ∧ w.stopped = false ∧ ¬(4 ≤ hour w.now ∧ hour w.now < 18) ∧
      (∀ t, w.shown = some t → day t ≠ day w.now ∧ t + 12 ≤ w.now) ∧
      (∃ e, w.pending = some e ∧ w.now < e) ∧ (∀ t, w.last = some t → t + 1 ≤ w.now) := by
  obtain ⟨now, start, stopped, last, src, cut, held, judged, issued, pending, shown⟩ := w
  cases shown <;> cases last <;> cases pending <;>
    simp [result, canShow, inPeriod, quiet, shownToday, today, farFromShown, live, idle] at h ⊢ <;> grind

/-- 規則 9: 出したら、その日はもう出さない（時計が同じ日の間、ほかに何が起きても）。 -/
theorem no_second_show (w : World) (t : Nat) (hs : w.shown = some t) (hd : day t = day w.now) :
    result w .fetch = false := by
  simp [result, canShow, shownToday, today, hs, hd]

/-- 出した時刻は `fetch` だけが変える。 -/
theorem shown_only_fetch (w : World) (e : Event) (h : e ≠ .fetch) : (step w e).shown = w.shown := by
  cases e <;> simp only [step] at h ⊢ <;> (repeat' split) <;> first | rfl | exact absurd rfl h

/-- 規則 5: 夕方の判定に要ること。控えがあり、17〜21 時で、今日の通常の判定から 2 時間以上、今日まだ出していない。 -/
theorem evening_needs (w : World) (h : canEvening w = true) :
    w.held = true ∧ 34 ≤ hour w.now ∧ hour w.now < 42 ∧
      (∃ t, w.judged = some t ∧ day t = day w.now ∧ t + 4 ≤ w.now) ∧
      (∀ t, w.evening = some t → day t ≠ day w.now) ∧ (∀ t, w.shown = some t → day t ≠ day w.now) := by
  obtain ⟨now, start, stopped, last, src, cut, held, judged, evening, issued, pending, shown⟩ := w
  cases judged <;> cases evening <;> cases shown <;>
    simp [canEvening, canAsk, eveningTime, judgedBefore, today, shownToday] at h ⊢ <;> grind

/-- 規則 5: 通常の判定は 1 日 1 回。 -/
theorem no_second_normal (w : World) (t : Nat) (h : w.judged = some t) (hd : day t = day w.now) :
    canNormal w = false := by
  simp [canNormal, today, h, hd]

/-- 規則 5: 夕方の判定は 1 日 1 回。 -/
theorem no_second_evening (w : World) (t : Nat) (h : w.evening = some t) (hd : day t = day w.now) :
    canEvening w = false := by
  simp [canEvening, today, h, hd]

/-- 規則 5: 通常と夕方をした日は、もう判定しない（1 日 2 回まで）。 -/
theorem no_third_judge (w : World) (t u : Nat) (h : w.judged = some t) (hd : day t = day w.now)
    (h' : w.evening = some u) (hd' : day u = day w.now) : result w .judge = false := by
  simp [result, canJudge, no_second_normal w t h hd, no_second_evening w u h' hd']

/-- 規則 5: 控えが無ければ、判定は 1 日 1 回のまま。 -/
theorem no_hold_no_second (w : World) (t : Nat) (h : w.judged = some t) (hd : day t = day w.now)
    (hh : w.held = false) : result w .judge = false := by
  simp [result, canJudge, no_second_normal w t h hd, canEvening, hh]

/-- 渡したら、必ずどちらか一方だけを今の時刻で記録する。 -/
theorem judge_records (w : World) (h : result w .judge = true) :
    ((step w .judge).judged = some w.now ∧ (step w .judge).evening = w.evening) ∨
      ((step w .judge).evening = some w.now ∧ (step w .judge).judged = w.judged) := by
  simp only [result, canJudge, Bool.or_eq_true] at h
  by_cases hn : canNormal w = true
  · left; simp [step, hn]
  · right; simp [step, hn, h.resolve_left hn]

/-- 判定した時刻は `judge` だけが変える（再起動でも消えない）。 -/
theorem judged_only_judge (w : World) (e : Event) (h : e ≠ .judge) :
    (step w e).judged = w.judged ∧ (step w e).evening = w.evening := by
  cases e <;> simp only [step] at h ⊢ <;> (repeat' split) <;> first | exact ⟨rfl, rfl⟩ | exact ⟨trivial, trivial⟩ | exact absurd rfl h

/-- 規則 1: 期間の外では判定も出すこともない。開始は何が起きても変わらない。 -/
theorem period_end (w : World) (h : w.start + 144 ≤ w.now) :
    result w .judge = false ∧ result w .fetch = false := by
  have : ¬ w.now < w.start + 144 := by omega
  simp [result, canJudge, canNormal, canEvening, canAsk, canShow, inPeriod, this]

theorem start_fixed (w : World) (e : Event) : (step w e).start = w.start := by
  cases e <;> simp only [step] <;> (repeat' split) <;> rfl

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
    judged := none, evening := none, issued := none, pending := none, shown := none }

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
      · simp [canNormal, canAsk] at hc
        simp at h; simp_all
      · exfalso
        simp only at h
        have hh := (h2 h).2.1
        simp only [canNormal, hh, Bool.or_false, Bool.and_eq_true] at hc
        have hm := hc.2
        unfold material at hm
        split at hm
        · simp at hm
        · rename_i t ht
          have := h3 t ht
          simp at hm; omega
    · split
      · rename_i hc
        refine ⟨fun h => ?_, fun h => ?_, h3⟩
        · simp [canEvening, canAsk] at hc
          simp at h; simp_all
        · have := (h2 h).2.1
          simp [canEvening, this] at hc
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
  simp [result, canJudge, canNormal, canEvening, hh, hm]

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

/-- 1 行: 開始、並び、最後の出来事の結果、今、停止、控え、通常の判定の時刻、夕方の判定の時刻、待ちの期限、最後に出した時刻。 -/
def line (s : Nat) (name : String) (r : Bool) (w : World) : String :=
  s!"{s} {name} {bit r} {w.now} {bit w.stopped} {bit w.held} {opt w.judged} {opt w.evening} {opt w.pending} {opt w.shown}"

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
  -- 15 時に開始した時の、終わり（72 時間後の 15 時）の手前 13 時 30 分から。
  let near := String.ofList (List.replicate 4 'c') ++ "Mcbbaaaaa"
  walkFrom 30 4 near
  -- 同じ所で判定して「話しかける」の後、期間の終わりをまたぐ。
  walkFrom 30 4 (near ++ "JT")
  -- 10 時に控えた日の 16 時 30 分から（夕方の判定が開く 17 時をまたぐ）。
  walkFrom 18 4 "MaaJHbaaaaa"
  -- 15 時 30 分に控えた日の 16 時 30 分から（17 時ではまだ 2 時間たっていない）。
  walkFrom 18 4 "MbaaaaaJHaa"
  -- 夕方の判定で「話しかける」の後、夜中の 1 時から（静音・日またぎ）。
  walkFrom 18 4 "MaaJHbaaaaaaJTbb"
  -- 夕方の判定でまた控えた次の朝 10 時から。
  walkFrom 18 4 "MaaJHbaaaaaaJHcbaa"
