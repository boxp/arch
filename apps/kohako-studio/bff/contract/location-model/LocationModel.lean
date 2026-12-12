/-!
# コハコの家: 「最後に分かっている位置」の共有の状態のモデル (BOXP-1198)

仕様（Obsidian の Projects/kohako-home/location-spec.md「決まり」B・C）から起こした規則。実装の写しではない。
規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean LocationModel.lean`
- 操作の並びの生成: `lean --run LocationModel.lean > cases.txt`
-/

set_option linter.unusedVariables false

/-- 共有の状態。 -/
inductive Sh | unset | on | off
  deriving DecidableEq, Repr

/-- 家の BFF が持つ本人用の 1 件。
`token`: 今の合い札の番号（0 = 無し）。合い札は発行した順に 1, 2, … と番号を振る（実装では推測できない文字列）。
`next`: 次に発行する合い札の番号。`fix`: 保存中の位置の取得時刻（位置の値そのものは省く。無し = none）。 -/
structure W where
  st : Sh
  everOff : Bool
  token : Nat
  next : Nat
  fix : Option Nat
  deriving DecidableEq, Repr

def init : W := { st := .unset, everOff := false, token := 0, next := 1, fix := none }

/-- 操作。`upd k t`: 合い札 k で取得時刻 t の位置を送る。`fail k`: 合い札 k で取得失敗を送る。
`restart`: BFF の再起動（ファイルから戻す）。`corrupt`: ファイルが壊れた状態で再起動する（決まり 8）。 -/
inductive Ev
  | on
  | off
  | migrate
  | upd (k t : Nat)
  | fail (k : Nat)
  | restart
  | corrupt
  deriving DecidableEq, Repr

/-- 操作の結果。`tok n`: ON・移行で合い札 n を返した。 -/
inductive Res | tok (n : Nat) | offOk | sharingOff | applied | ignored | failed | ok
  deriving DecidableEq, Repr

/-- 明示 OFF・壊れたファイル: 値と合い札を消し、`everOff` を真にする。 -/
def offState (w : W) : W := { w with st := .off, everOff := true, token := 0, fix := none }

/-- 新しい合い札で ON にする（値は無い）。 -/
def fresh (w : W) : W := { w with st := .on, token := w.next, next := w.next + 1, fix := none }

def accepts (w : W) (k : Nat) : Bool := w.st == .on && w.token != 0 && k == w.token

def newer (fix : Option Nat) (t : Nat) : Bool :=
  match fix with
  | none => true
  | some a => decide (a < t)

def step (w : W) : Ev → W × Res
  | .on => if w.st = .on then (w, .tok w.token) else (fresh w, .tok w.next)
  | .off => (offState w, .offOk)
  | .migrate =>
      if w.everOff then (w, .sharingOff)
      else match w.st with
        | .unset => (fresh w, .tok w.next)
        | .on => (w, .tok w.token)
        | .off => (w, .sharingOff)
  | .upd k t =>
      if accepts w k then
        if newer w.fix t then ({ w with fix := some t }, .applied) else (w, .ignored)
      else (w, .sharingOff)
  | .fail k => if accepts w k then (w, .failed) else (w, .sharingOff)
  | .restart => (w, .ok)
  | .corrupt => (offState w, .ok)

def run (w : W) : List Ev → W
  | [] => w
  | e :: es => run (step w e).1 es

/-! ## 不変条件 -/

/-- どの操作の後も成り立つ: ON でなければ値も合い札も無い／合い札は発行済みの番号／OFF なら everOff。 -/
def Good (w : W) : Prop :=
  (w.st ≠ .on → w.fix = none ∧ w.token = 0) ∧ w.token < w.next ∧ (w.st = .on → w.token ≠ 0)
  ∧ (w.st = .off → w.everOff = true)

theorem good_init : Good init := by
  simp [Good, init]

theorem good_step (w : W) (e : Ev) (h : Good w) : Good (step w e).1 := by
  obtain ⟨h1, h2, h3, h4⟩ := h
  cases e with
  | on =>
    by_cases hs : w.st = .on
    · simp [step, hs]; exact ⟨fun h => absurd hs h, h2, fun _ => h3 hs, fun h => by simp [hs] at h⟩
    · simp [step, hs, fresh, Good]; omega
  | off => simp [step, offState, Good]; omega
  | migrate =>
    by_cases he : w.everOff = true
    · simp [step, he]; exact ⟨h1, h2, h3, h4⟩
    · cases hs : w.st with
      | unset => simp [step, he, hs, fresh, Good]; omega
      | on => simp [step, he, hs]; exact ⟨fun h => absurd hs h, h2, fun _ => h3 hs, fun h => by simp [hs] at h⟩
      | off => simp [step, he, hs]; exact ⟨h1, h2, h3, h4⟩
  | upd k t =>
    simp only [step]
    by_cases ha : accepts w k = true
    · have hs : w.st = .on := by simp [accepts] at ha; exact ha.1.1
      by_cases hn : newer w.fix t = true
      · simp [ha, hn, Good, hs]; exact ⟨h2, h3 hs⟩
      · simp [ha, hn]; exact ⟨h1, h2, h3, h4⟩
    · simp [ha]; exact ⟨h1, h2, h3, h4⟩
  | fail k =>
    simp only [step]
    by_cases ha : accepts w k = true
    · simp [ha]; exact ⟨h1, h2, h3, h4⟩
    · simp [ha]; exact ⟨h1, h2, h3, h4⟩
  | restart => simp [step]; exact ⟨h1, h2, h3, h4⟩
  | corrupt => simp [step, offState, Good]; omega

theorem good_run (w : W) (es : List Ev) (h : Good w) : Good (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (good_step w e h)

/-! ## 仕様の性質 -/

/-- (d) OFF の間は値が無い（初期状態から、どの並びの後でも）。 -/
theorem off_no_value (es : List Ev) (h : (run init es).st = .off) : (run init es).fix = none :=
  ((good_run init es good_init).1 (by simp [h])).1

/-- 明示 OFF の後、明示 ON を含まない並びでは、ON にならず値も入らない（性質 (a)・(c)）。 -/
def Closed (w : W) : Prop := w.st ≠ .on ∧ w.everOff = true ∧ w.fix = none

theorem closed_step (w : W) (e : Ev) (hne : e ≠ .on) (h : Closed w) : Closed (step w e).1 := by
  obtain ⟨h1, h2, h3⟩ := h
  cases e with
  | on => exact absurd rfl hne
  | off => simp [step, offState, Closed]
  | migrate => simp [step, h2]; exact ⟨h1, h2, h3⟩
  | upd k t =>
    have : accepts w k = false := by simp [accepts, h1]
    simp [step, this]; exact ⟨h1, h2, h3⟩
  | fail k =>
    have : accepts w k = false := by simp [accepts, h1]
    simp [step, this]; exact ⟨h1, h2, h3⟩
  | restart => simp [step]; exact ⟨h1, h2, h3⟩
  | corrupt => simp [step, offState, Closed]

theorem closed_run (w : W) (es : List Ev) (hne : ∀ e ∈ es, e ≠ .on) (h : Closed w) : Closed (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih =>
    exact ih _ (fun x hx => hne x (List.mem_cons_of_mem e hx)) (closed_step w e (hne e (List.mem_cons_self ..)) h)

/-- (a) 明示 OFF の後は、明示 ON まで値が入らず ON にもならない（どの状態から OFF にしても）。 -/
theorem off_until_on (w : W) (es : List Ev) (hne : ∀ e ∈ es, e ≠ .on) :
    (run (step w .off).1 es).st ≠ .on ∧ (run (step w .off).1 es).fix = none := by
  have h0 : Closed (step w .off).1 := by simp [step, offState, Closed]
  have := closed_run _ es hne h0
  exact ⟨this.1, this.2.2⟩

/-- (b) 自動（移行）で ON になるのは、`unset` かつ `everOff` 偽の時だけ。 -/
theorem migrate_on_only_from_unset (w : W) (h : (step w .migrate).1.st = .on) (hw : w.st ≠ .on) :
    w.st = .unset ∧ w.everOff = false := by
  cases he : w.everOff with
  | true => simp [step, he] at h; exact absurd h hw
  | false =>
    cases hs : w.st with
    | unset => exact ⟨rfl, rfl⟩
    | on => exact absurd hs hw
    | off => simp [step, he, hs] at h

/-- (c) `everOff` は一度真になったら、どの操作でも偽に戻らない。 -/
theorem everOff_sticky (w : W) (e : Ev) (h : w.everOff = true) : (step w e).1.everOff = true := by
  cases e with
  | on => by_cases hs : w.st = .on <;> simp [step, hs, fresh, h]
  | off => simp [step, offState]
  | migrate => simp [step, h]
  | upd k t =>
    simp only [step]
    by_cases ha : accepts w k = true
    · by_cases hn : newer w.fix t = true <;> simp [ha, hn, h]
    · simp [ha, h]
  | fail k => simp only [step]; by_cases ha : accepts w k = true <;> simp [ha, h]
  | restart => simp [step, h]
  | corrupt => simp [step, offState]

/-- (c) `everOff` が真なら、移行は何も変えずに断る。 -/
theorem migrate_refused_after_off (w : W) (h : w.everOff = true) : step w .migrate = (w, .sharingOff) := by
  simp [step, h]

/-- (e) 今の合い札でない更新は、何も変えずに断られる。 -/
theorem stale_token_refused (w : W) (k t : Nat) (hk : k ≠ w.token) :
    step w (.upd k t) = (w, .sharingOff) ∧ step w (.fail k) = (w, .sharingOff) := by
  have : accepts w k = false := by simp [accepts, hk]
  simp [step, this]

/-- (e) ON にし直すと、合い札はそれまでに発行したどの番号とも違う（以前の合い札は二度と通らない）。 -/
theorem reissue_is_new (w : W) (h : Good w) (hs : w.st ≠ .on) (old : Nat) (hold : old < w.next) :
    (step w .on).1.token ≠ old ∧ (step w .on).1.token = w.next := by
  simp [step, hs, fresh]; omega

/-- (f) 値は受理した中で取得時刻が最大の 1 件: ON の間、どの更新でも保存中の取得時刻は減らず、受理されれば送った時刻。 -/
theorem latest_only (w : W) (k t a : Nat) (ha : w.fix = some a) :
    ∃ b, (step w (.upd k t)).1.fix = some b ∧ a ≤ b := by
  simp only [step]
  by_cases hac : accepts w k = true
  · by_cases hn : newer w.fix t = true
    · simp [ha, newer] at hn; simp [hac, ha, newer, hn]; omega
    · rw [ha] at hn; simp [hac, hn, ha]
  · simp [hac, ha]

theorem applied_stores (w : W) (k t : Nat) (h : (step w (.upd k t)).2 = .applied) :
    (step w (.upd k t)).1.fix = some t ∧ newer w.fix t = true := by
  simp only [step] at h ⊢
  by_cases hac : accepts w k = true
  · by_cases hn : newer w.fix t = true
    · simp [hac, hn]
    · simp [hac, hn] at h
  · simp [hac] at h

/-! ## 操作の並び（実装照合用）: 合い札 1・2、取得時刻 1・2 を使う長さ 4 までの並びを全て出す -/

def events : List (String × Ev) :=
  [("N", .on), ("F", .off), ("M", .migrate),
   ("U11", .upd 1 1), ("U12", .upd 1 2), ("U21", .upd 2 1), ("U22", .upd 2 2),
   ("E1", .fail 1), ("E2", .fail 2), ("R", .restart), ("C", .corrupt)]

def resName : Res → String
  | .tok n => s!"tok{n}" | .offOk => "off" | .sharingOff => "sharing_off" | .applied => "applied"
  | .ignored => "ignored" | .failed => "failed" | .ok => "ok"

def shName : Sh → String
  | .unset => "unset" | .on => "on" | .off => "off"

def bit (b : Bool) : String := if b then "1" else "0"

/-- 1 行: 並び、各操作の結果、最後の状態（共有・everOff・合い札の番号・取得時刻 か -）。 -/
def line (name res : String) (w : W) : String :=
  s!"{name} {res} {shName w.st} {bit w.everOff} {w.token} {match w.fix with | none => "-" | some t => toString t}"

partial def walk (depth : Nat) (name res : String) (w : W) : IO Unit := do
  if depth = 0 then return
  for (n, e) in events do
    let (w', r) := step w e
    let name' := if name.isEmpty then n else s!"{name}.{n}"
    let res' := if res.isEmpty then resName r else s!"{res}.{resName r}"
    IO.println (line name' res' w')
    walk (depth - 1) name' res' w'

def main : IO Unit := walk 4 "" "" init
