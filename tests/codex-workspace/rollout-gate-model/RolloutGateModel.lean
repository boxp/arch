import Std.Data.HashSet

/-!
# 更新の門のモデル（BOXP-1547）

仕様の正本: Obsidian vault `Projects/codex-workspace-restart/spec.md` の R8〜R10・R12〜R14。
実行器の見回り 1 回の判断だけを扱う。Kubernetes と Argo CD の応答の読み取り、門の Pod が自分で開く動き（R11）、
開けた後に始まる回の扱いは、モデルの外（README の「扱わないもの」）。
時刻は分の自然数。門・画像・実行器の Pod は番号で表す。
-/

/-- 立っている門。`born` は門の Pod ができた時刻。 -/
structure Gate where
  id : Nat
  img : Nat
  born : Nat
  deriving DecidableEq, Repr, Hashable

inductive Act where
  | hold       -- 「待って」と言う
  | openIt     -- 開ける
  | supersede  -- 古い画像を捨てて、新しい方の取得からやり直す
  deriving DecidableEq, Repr, Hashable

inductive Why where
  | noRestart | urgent | manual | limit | newer | newestNoRestart | break | busy
  deriving DecidableEq, Repr, Hashable

/-- 門へ送った合図の記録。送る前に書く（R14）。 -/
structure Sent where
  gate : Nat
  act : Act
  why : Why
  at_ : Nat
  owner : Nat
  restart : Bool
  deriving DecidableEq, Repr, Hashable

/-- 実行器がファイルに残す状態。 -/
structure St where
  since : Option Nat := none     -- まだ入っていない更新の、最初の門ができた時刻
  givenUp : List Nat := []       -- 新しい方のために捨てた画像
  sent : Option Sent := none
  deriving DecidableEq, Repr, Hashable

inductive Seen where
  | unreadable
  | absent
  | present (g : Gate)
  deriving DecidableEq, Repr

/-- 見回り 1 回で見えるもの。 -/
structure In where
  now : Nat
  owner : Nat
  running : Nat     -- 動いている回
  seen : Seen
  restart : Bool    -- 最新の commit と比べて、Deployment に差がある（読めない時も true）
  stale : Bool      -- 門の待つ同期は、その最新の commit より古い
  newer : Bool      -- 最新の commit は、もっと新しい画像を求めている
  manual : Bool     -- 人が手で始めた同期
  urgent : Bool     -- 急ぎの依頼から 60 分以内
  deriving DecidableEq, Repr

structure Out where
  st : St
  act : Option (Act × Why)
  holdStarts : Bool
  deriving DecidableEq, Repr

def oneAt : Nat := 60
def twoAt : Nat := 180
def limitAt : Nat := 240
def startHold : Nat := 5

/-- R8: 待ち時間ごとに、何本まで動いていても開けるか（4 時間からは `judge` が無条件に開ける）。 -/
def allowed (waited : Nat) : Nat :=
  if twoAt ≤ waited then 2 else if oneAt ≤ waited then 1 else 0

/-- この門を開けると Pod が替わりうるか。差は最新の commit と比べた物なので、門の待つ同期がそれより古い時は、
差が無く見えても替わりうる（待っている変更が取り消された時）。 -/
def replaces (i : In) : Bool := i.restart || i.stale

/-- まだ合図を送っていない門への判断。上から順に当てはめる。 -/
def judge (waited : Nat) (img : Nat) (givenUp : List Nat) (i : In) : Act × Why :=
  if !replaces i then (.openIt, .noRestart)
  else if i.urgent then (.openIt, .urgent)
  else if i.manual then (.openIt, .manual)
  else if limitAt ≤ waited then (.openIt, .limit)
  else if i.newer && !givenUp.contains img then (.supersede, .newer)
  else if !i.restart && !i.newer then (.supersede, .newestNoRestart)   -- 最新の版なら、Pod を替えずに済む
  else if i.running ≤ allowed waited then (.openIt, .break)
  else (.hold, .busy)

/-- 合図を送った門が、まだ立っている。 -/
def sameGate (t : Sent) : Seen → Bool
  | .present g => g.id == t.gate
  | _ => false

/-- 開けた更新が済んだ: 門が替わったか消えていて、実行器の Pod が替わったか、Pod の替わらない同期だった。 -/
def finished (t : Sent) (i : In) : Bool :=
  t.act == .openIt && !sameGate t i.seen && (t.owner != i.owner || !t.restart)

/-- 開けた後、新しい回の開始を止めている間（R14）。 -/
def holding (s : St) (i : In) : Bool :=
  match s.sent with
  | some t => t.act == .openIt && t.restart && t.owner == i.owner && decide (i.now < t.at_ + startHold)
  | none => false

def forget (s : St) (i : In) : St :=
  match s.sent with
  | some t => if finished t i then {} else s
  | none => s

/-- 門が立っている時。 -/
def answer (s : St) (g : Gate) (i : In) : St × (Act × Why) :=
  let fresh : St × (Act × Why) :=
    let since := s.since.getD g.born
    let j := judge (i.now - since) g.img s.givenUp i
    ({ since := some since
       givenUp := if j.2 = .newer then g.img :: s.givenUp else s.givenUp
       sent := if j.1 = .hold then none else some ⟨g.id, j.1, j.2, i.now, i.owner, replaces i⟩ }, j)
  match s.sent with
  | some t =>
    if t.gate = g.id then
      -- 同じ門には同じ合図を送り直す。開始を止める時間は、最後に送った時から数える。
      ({ s with sent := some { t with at_ := i.now, owner := i.owner } }, (t.act, t.why))
    else fresh
  | none => fresh

/-- 見回り 1 回。 -/
def tick (s : St) (i : In) : Out :=
  match i.seen with
  | .unreadable => ⟨s, none, holding s i⟩
  | .absent =>
    let s := forget s i
    if !holding s i && !i.restart then ⟨{}, none, false⟩ else ⟨s, none, holding s i⟩
  | .present g =>
    let r := answer (forget s i) g i
    ⟨r.1, some r.2, holding r.1 i⟩

/-! ## 性質 -/

/-- まだ合図を送っていない門か（`forget` の後で見る）。 -/
def unanswered (s : St) (g : Gate) (i : In) : Prop :=
  ∀ t, (forget s i).sent = some t → t.gate ≠ g.id

/-- まだ入っていない更新の待ち時間。 -/
def waited (s : St) (g : Gate) (i : In) : Nat := i.now - (forget s i).since.getD g.born

theorem tick_fresh (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i) :
    (tick s i).act = some (judge (waited s g i) g.img (forget s i).givenUp i)
    ∧ (tick s i).st.since = some ((forget s i).since.getD g.born) := by
  unfold unanswered at hu
  cases h : (forget s i).sent with
  | none => simp [tick, hg, answer, h, waited]
  | some t => simp [tick, hg, answer, h, waited, hu t h]

/-- R8: 待ち時間が 4 時間に達したら、何本動いていても必ず開ける。待たせも、捨てもしない。 -/
theorem limit_opens (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i)
    (hw : limitAt ≤ waited s g i) : ∃ w, (tick s i).act = some (.openIt, w) := by
  rw [(tick_fresh s g i hg hu).1]
  unfold judge
  (repeat' split) <;> simp_all

/-- R8・R10・R13: 開けるのは、どれかの理由がある時だけ。 -/
theorem open_has_reason (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i) (w : Why)
    (h : (tick s i).act = some (.openIt, w)) :
    replaces i = false ∨ i.urgent = true ∨ i.manual = true ∨ limitAt ≤ waited s g i
    ∨ (twoAt ≤ waited s g i ∧ i.running ≤ 2) ∨ (oneAt ≤ waited s g i ∧ i.running ≤ 1) ∨ i.running = 0 := by
  rw [(tick_fresh s g i hg hu).1] at h
  unfold judge at h
  by_cases h1 : replaces i <;> by_cases h2 : i.urgent <;> by_cases h3 : i.manual <;>
    by_cases h4 : limitAt ≤ waited s g i <;> simp_all
  split at h
  · simp at h
  · split at h
    · simp at h
    · split at h
      · next hr =>
        unfold allowed at hr
        split at hr
        · omega
        · split at hr <;> omega
      · simp at h

/-- R8: ふだんの更新は、待ち時間が 1 時間までは、動いている回があるうちは開けない。 -/
theorem first_hour_waits_for_idle (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i)
    (hr : replaces i = true) (h1 : i.urgent = false) (h2 : i.manual = false)
    (hw : waited s g i < oneAt) (hn : 0 < i.running) (w : Why) : (tick s i).act ≠ some (.openIt, w) := by
  intro h
  rcases open_has_reason s g i hg hu w h with h' | h' | h' | h' | h' | h' | h'
  · simp [hr] at h'
  · simp [h1] at h'
  · simp [h2] at h'
  · simp only [limitAt, oneAt] at *; omega
  · simp only [twoAt, oneAt] at *; omega
  · omega
  · omega

/-- R9: 待たせている間は、新しい回の開始を止めない。 -/
theorem waiting_never_holds_starts (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i)
    (w : Why) (h : (tick s i).act = some (.hold, w)) : (tick s i).holdStarts = false := by
  have hj := (tick_fresh s g i hg hu).1
  rw [h] at hj
  have hj' : judge (waited s g i) g.img (forget s i).givenUp i = (.hold, w) := by simpa using hj.symm
  unfold unanswered at hu
  cases hs : (forget s i).sent with
  | none => simp [tick, hg, answer, hs, holding, waited] at *; simp [hj']
  | some t =>
    have := hu t hs
    simp [tick, hg, answer, hs, holding, waited, this] at *; simp [hj']

/-- R12: 待ち時間は数え直さない。更新が済んだと分かるまで、始まりの時刻は変わらない。 -/
theorem clock_never_restarts (s : St) (i : In) (t0 : Nat) (h0 : s.since = some t0)
    (hf : ∀ t, s.sent = some t → finished t i = false) (hr : i.seen = .absent → i.restart = true) :
    (tick s i).st.since = some t0 := by
  have hk : forget s i = s := by
    unfold forget; split
    · next t ht => simp [hf t ht]
    · rfl
  cases hs : i.seen with
  | unreadable => simp [tick, hs, h0]
  | absent => simp [tick, hs, hk, hr hs, h0]
  | present g =>
    simp only [tick, hs, hk]
    unfold answer
    split
    · split
      · exact h0
      · simp [h0]
    · simp [h0]

/-- R12: 新しい画像のために譲ると答えたら、その画像は記録に残る。 -/
theorem giving_up_is_recorded (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i)
    (h : (tick s i).act = some (.supersede, .newer)) : (tick s i).st.givenUp = g.img :: (forget s i).givenUp := by
  have hj := (tick_fresh s g i hg hu).1
  rw [h] at hj
  have hj' : judge (waited s g i) g.img (forget s i).givenUp i = (.supersede, .newer) := by simpa using hj.symm
  unfold unanswered at hu
  cases hs : (forget s i).sent with
  | none => simp [tick, hg, answer, hs, waited] at *; simp [hj']
  | some t =>
    have := hu t hs
    simp [tick, hg, answer, hs, waited, this] at *; simp [hj']

/-- R12: 譲るのは、まだ譲っていない画像より新しい画像が来た時か、もっと新しい commit があって、それなら Pod が替わらない時だけ。
だから 1 つの更新の間に、新しい画像を理由に同じ画像を捨てるのは 1 度だけ。 -/
theorem gives_up_once (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i) (w : Why)
    (h : (tick s i).act = some (.supersede, w)) :
    (w = .newer ∧ i.newer = true ∧ g.img ∉ (forget s i).givenUp)
    ∨ (w = .newestNoRestart ∧ i.restart = false ∧ i.stale = true) := by
  have hj := (tick_fresh s g i hg hu).1
  rw [h] at hj
  have hj' : judge (waited s g i) g.img (forget s i).givenUp i = (.supersede, w) := by simpa using hj.symm
  unfold judge at hj'
  split at hj'
  · simp at hj'
  · next hr =>
    split at hj'
    · simp at hj'
    · split at hj'
      · simp at hj'
      · split at hj'
        · simp at hj'
        · split at hj'
          · next hh => simp at hh hj'; exact Or.inl ⟨hj'.symm, hh.1, hh.2⟩
          · split at hj'
            · next hd =>
              simp at hd hj' hr
              exact Or.inr ⟨hj'.symm, hd.1, by simpa [replaces, hd.1] using hr⟩
            · split at hj' <;> simp at hj'

/-- R10: 「Pod は替わらない」として開けるのは、門の待つ同期が最新で、差が無い時だけ。 -/
theorem no_restart_is_sure (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i)
    (h : (tick s i).act = some (.openIt, .noRestart)) : i.restart = false ∧ i.stale = false := by
  rw [(tick_fresh s g i hg hu).1] at h
  unfold judge at h
  (repeat' split at h) <;> simp_all [replaces]

/-- 捨てた画像の記録は、更新が済むまで減らない。 -/
theorem given_up_is_kept (s : St) (i : In) (x : Nat) (hx : x ∈ s.givenUp)
    (hf : ∀ t, s.sent = some t → finished t i = false) (hr : i.seen = .absent → i.restart = true) :
    x ∈ (tick s i).st.givenUp := by
  have hk : forget s i = s := by
    unfold forget; split
    · next t ht => simp [hf t ht]
    · rfl
  cases hs : i.seen with
  | unreadable => simp [tick, hs, hx]
  | absent => simp [tick, hs, hk, hr hs, hx]
  | present g =>
    simp only [tick, hs, hk]
    unfold answer
    split
    · split
      · exact hx
      · simp only; split <;> simp [hx]
    · simp only; split <;> simp [hx]

/-- R14: 開始を止めるのは、この実行器の Pod が、Pod の替わる更新の門へ「開ける」を最後に送ってから 5 分の間だけ。 -/
theorem start_hold_is_short (s : St) (i : In) (h : (tick s i).holdStarts = true) :
    ∃ t, (tick s i).st.sent = some t ∧ t.act = .openIt ∧ t.restart = true ∧ t.owner = i.owner ∧ i.now < t.at_ + startHold := by
  have key : ∀ x : St, holding x i = true →
      ∃ t, x.sent = some t ∧ t.act = .openIt ∧ t.restart = true ∧ t.owner = i.owner ∧ i.now < t.at_ + startHold := by
    intro x hx
    unfold holding at hx
    split at hx
    · next t ht => simp at hx; exact ⟨t, ht, by simp_all⟩
    · simp at hx
  cases hs : i.seen with
  | unreadable => simp only [tick, hs] at h ⊢; exact key _ h
  | absent =>
    simp only [tick, hs] at h ⊢
    split at h
    · simp at h
    · next hc => rw [ite_eq_right_of_eq_false _ _ (by simpa using hc)]; exact key _ h
  | present g => simp only [tick, hs] at h ⊢; exact key _ h

/-- R14: Pod の替わる更新の門を開けた見回りでは、必ず開始を止める。 -/
theorem open_holds_starts (s : St) (g : Gate) (i : In) (hg : i.seen = .present g) (hu : unanswered s g i) (w : Why)
    (hr : replaces i = true) (h : (tick s i).act = some (.openIt, w)) : (tick s i).holdStarts = true := by
  have hj := (tick_fresh s g i hg hu).1
  rw [h] at hj
  have hj' : judge (waited s g i) g.img (forget s i).givenUp i = (.openIt, w) := by simpa using hj.symm
  unfold unanswered at hu
  cases hs : (forget s i).sent with
  | none => simp [tick, hg, answer, hs, holding, waited, startHold, hr] at *; simp [hj']
  | some t =>
    have := hu t hs
    simp [tick, hg, answer, hs, holding, waited, startHold, this, hr] at *; simp [hj']

/-- R14: 合図を送った門がまだ立っていたら、同じ合図を送り直す。途中で落ちても、判断は変わらない。 -/
theorem resend_same (s : St) (g : Gate) (i : In) (t : Sent) (hg : i.seen = .present g) (ht : s.sent = some t)
    (hi : t.gate = g.id) : (tick s i).act = some (t.act, t.why) ∧ (tick s i).st.since = s.since := by
  have hk : forget s i = s := by
    unfold forget; simp [ht, finished, sameGate, hg, hi]
  simp [tick, hg, hk, answer, ht, hi]

/-- 読めない見回りは、何も決めず、記録も変えない（門は 5 分で自分で開く: R11）。 -/
theorem unreadable_changes_nothing (s : St) (i : In) (h : i.seen = .unreadable) :
    (tick s i).act = none ∧ (tick s i).st = s := by simp [tick, h]

/-! ## 手順の機械生成（再生テスト用）

まわりの出来事（門が立つ・Pod が替わる・時間が進む）を 1 つ起こしてから見回りを 1 回、を 1 手とする。
手順の各行は「見回りで見えたもの => その後にこうなっているはず」だけを書くので、再生する側は出来事を知らなくてよい。
-/

structure World where
  now : Nat := 0
  owner : Nat := 0
  gate : Option Gate := none
  lastId : Nat := 0
  img : Nat := 0
  restart : Bool := false
  stale : Bool := false
  newer : Bool := false
  manual : Bool := false
  urgentAt : Option Nat := none
  st : St := {}

def urgentFor : Nat := 60

def World.urgent (w : World) : Bool :=
  match w.urgentAt with
  | some u => decide (w.now < u + urgentFor)
  | none => false

/-- 時刻 `t` まで進める。進まない時は、起きない出来事とする。 -/
def World.jump (w : World) (t : Nat) : Option World := if w.now < t then some { w with now := t } else none

/-- 待ち時間の次の区切り（1・3・4 時間）。 -/
def World.nextMark (w : World) : Option Nat := do
  let s ← w.st.since
  [oneAt, twoAt, limitAt].map (s + ·) |>.find? (w.now < ·)

def World.stand (w : World) (img : Nat) (restart manual : Bool) : Option World :=
  if w.gate.isSome then none
  else some { w with gate := some ⟨w.lastId + 1, img, w.now⟩, lastId := w.lastId + 1, img, restart, manual, stale := false, newer := false }

/-- 次の門に替わる。譲った門の後は 30 秒もかからないので、見回りの間に入れ替わる事がある。 -/
def World.next (w : World) (img : Nat) : Option World :=
  if w.gate.isSome then { w with gate := none }.stand img true false else none

/-- 起きうる出来事。起きられない時は none。 -/
def events : List (World → Option World) :=
  [ some,                                                                  -- 何も起きない
    fun w => w.stand (w.img + 1) true false,                               -- 新しい画像の門が立つ
    fun w => w.stand w.img true false,                                     -- 同じ画像の門がもう一度立つ（同期のやり直し）
    fun w => w.stand w.img false false,                                    -- Pod の替わらない変更の門が立つ
    fun w => w.stand (w.img + 1) true true,                                -- 人が手で始めた同期の門が立つ
    fun w => w.next (w.img + 1),                                           -- 新しい画像の門に替わる
    fun w => w.next w.img,                                                 -- 同じ画像の門に替わる（門の Pod の作り直し）
    fun w => if w.gate.isSome && !w.newer then some { w with newer := true, stale := true, restart := true } else none, -- もっと新しい画像が来る
    fun w => if w.gate.isSome && !w.stale then some { w with stale := true } else none,    -- ほかの commit が入る（差は変わらない）
    fun w => if w.gate.isSome && w.restart then some { w with restart := false, newer := false, stale := true } else none, -- 待っている変更が取り消される
    fun w => if w.gate.isSome && w.restart then some { w with restart := false, newer := true, stale := true } else none,  -- 取り消されて、prepull だけが新しくなる
    fun w => if w.gate.isSome then some { w with gate := none, newer := false, stale := false } else none, -- 門が終わり、まだ入っていない
    fun w => if w.gate.isSome then some { w with gate := none, newer := false, stale := false, restart := false } else none, -- 門が終わり、差が無くなる
    fun w => some { w with owner := w.owner + 1, gate := none, newer := false, stale := false, restart := false },           -- 更新が入り、Pod が替わる
    fun w => some { w with owner := w.owner + 1 },                         -- 別の理由（ノードの故障など）で Pod が替わる
    fun w => some { w with urgentAt := some w.now },                       -- 急ぎの依頼
    fun w => do w.jump ((← w.nextMark) - 1),                               -- 待ち時間の区切りの 1 分前
    fun w => do w.jump (← w.nextMark),                                     -- 待ち時間の区切り
    fun w => do w.jump ((← w.st.since) + limitAt),                         -- 待ち時間の上限
    fun w => do w.jump ((← w.st.sent).at_ + startHold - 1),                -- 開始止めが終わる 1 分前
    fun w => do w.jump ((← w.st.sent).at_ + startHold),                    -- 開始止めが終わる時
    fun w => do w.jump ((← w.urgentAt) + urgentFor - 1),                   -- 急ぎの依頼が切れる 1 分前
    fun w => do w.jump ((← w.urgentAt) + urgentFor) ]                      -- 急ぎの依頼が切れる時

/-- 見回りの種類: 動いている回が 0〜3 本、または門の一覧が読めない。 -/
def ticks : List (Nat × Bool) := [(0, true), (1, true), (2, true), (3, true), (1, false)]

def World.input (w : World) (running : Nat) (readable : Bool) : In :=
  { now := w.now, owner := w.owner, running, restart := w.restart, stale := w.stale, newer := w.newer, manual := w.manual, urgent := w.urgent,
    seen := if !readable then .unreadable else match w.gate with | some g => .present g | none => .absent }

def Act.name : Act → String
  | .hold => "hold" | .openIt => "open" | .supersede => "supersede"

def Why.name : Why → String
  | .noRestart => "no-restart" | .urgent => "urgent" | .manual => "manual-sync" | .limit => "limit"
  | .newer => "newer-image" | .newestNoRestart => "newest-no-restart" | .break => "break" | .busy => "busy"

def opt {α} (f : α → String) : Option α → String
  | some a => f a
  | none => "-"

def showIn (i : In) : String :=
  let seen := match i.seen with | .unreadable => "?" | .absent => "-" | .present g => s!"{g.id}.{g.img}.{g.born}"
  let flags := (if i.restart then "r" else "") ++ (if i.stale then "s" else "") ++ (if i.newer then "n" else "") ++ (if i.manual then "m" else "") ++ (if i.urgent then "u" else "")
  s!"{i.now},{i.owner},{i.running},{seen},{if flags.isEmpty then "-" else flags}"

def showOut (o : Out) : String :=
  let sent := opt (fun (t : Sent) => s!"{t.gate}.{t.act.name}.{t.why.name}.{t.at_}.{t.owner}.{if t.restart then "r" else "-"}") o.st.sent
  let given := if o.st.givenUp.isEmpty then "-" else "+".intercalate (o.st.givenUp.map toString)
  s!"{opt (fun (a : Act × Why) => s!"{a.1.name}.{a.2.name}") o.act},{if o.holdStarts then "H" else "-"},{opt toString o.st.since},{given},{sent}"

/-- 判断に効く違いだけを残した状態。同じ `Key` の状態からは、もう先へ進めない（生成が有限で終わる）。 -/
structure Key where
  gate : Option (Bool × Bool × Nat)      -- 合図を送った門か、捨てた画像か、立ってからの分（始まりの時刻が無い時だけ効く）
  waited : Option Nat
  sent : Option (Act × Bool × Bool × Nat)  -- 合図、Pod が替わるか、今の実行器か、送ってからの分
  imgGivenUp : Bool
  flags : Bool × Bool × Bool × Bool
  urgent : Option Nat
  deriving DecidableEq, Hashable

def key (w : World) : Key :=
  { gate := w.gate.map fun g => ((w.st.sent.map (·.gate)) == some g.id, w.st.givenUp.contains g.img,
      if w.st.since.isNone then min (w.now - g.born) (limitAt + 1) else 0)
    waited := w.st.since.map fun s => min (w.now - s) (limitAt + 1)
    sent := w.st.sent.map fun t => (t.act, t.restart, t.owner == w.owner, min (w.now - t.at_) (startHold + 1))
    imgGivenUp := w.st.givenUp.contains w.img
    flags := (w.restart, w.stale, w.newer, w.manual)
    urgent := w.urgentAt.bind fun u => if w.now < u + urgentFor then some (w.now - u) else none }

/-- 初期状態から `depth - 1` 手以内で届く全ての状態（`key` で同一視）から、全部の 1 手を 1 回ずつ通る手順。 -/
def cover (depth : Nat) : IO Unit := do
  let mut seen : Std.HashSet Key := Std.HashSet.emptyWithCapacity.insert (key {})
  let mut frontier : List (World × List String) := [({}, [])]
  for _ in [0:depth] do
    let mut next : List (World × List String) := []
    for (w, path) in frontier do
      let mut done : Std.HashSet String := Std.HashSet.emptyWithCapacity
      for e in events do
        let some w1 := e w | continue
        for (n, readable) in ticks do
          let i := w1.input n readable
          let o := tick w1.st i
          let w2 := { w1 with st := o.st }
          let path' := s!"{showIn i}=>{showOut o}" :: path
          if !seen.contains (key w2) then
            seen := seen.insert (key w2)
            next := (w2, path') :: next
          else if !done.contains (showIn i) then
            IO.println (";".intercalate path'.reverse)
          done := done.insert (showIn i)
    frontier := next.reverse
  for (_, path) in frontier do
    IO.println (";".intercalate path.reverse)

def main (args : List String) : IO Unit := do
  match args with
  | ["cover", n] => cover n.toNat!
  | _ => IO.eprintln "usage: lean --run RolloutGateModel.lean cover DEPTH"
