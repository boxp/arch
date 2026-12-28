/-!
# コハコの家: スマホ中継の依頼箱のモデル (BOXP-1304)

仕様（Obsidian の Projects/kohako-android-relay/relay-spec.md「依頼 1 件の状態」と「決まり」1〜8）から起こした規則。
実装の写しではない。規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean PhoneRelayModel.lean`
- 操作の並びの生成: `lean --run PhoneRelayModel.lean | gzip -n -9 > cases.txt.gz`

形: 未完了の依頼は高々 1 件（決まり 2）なので、終わった依頼の並び `fin` と、未完了の依頼 `cur` に分ける。
依頼の番号は作った順で、`cur` の番号は `fin.length`。
-/

set_option linter.unusedVariables false

/-- 依頼の種類。`direct`: 家／Even が置いた status・media と、家の画面で本人が置いた search（機能 media で代表）。
`ask`: コハコが置いた search（家の画面で 1 回ごとに許可が要る。機能 search）。 -/
inductive K | direct | ask
  deriving DecidableEq, Repr

/-- 未完了の状態: 確認待ち・配達待ち・実行中。 -/
inductive Op | awaiting | pending | running
  deriving DecidableEq, Repr

/-- 終わった状態: 完了・端末で拒否・結果不明・期限切れ・取消。 -/
inductive Done | done | refused | unknown | expired | cancelled
  deriving DecidableEq, Repr

/-- 未完了の依頼。`late`: いまの段の期限（確認 2 分・配達 30 秒・結果 10 秒）を過ぎた。 -/
structure Cur where
  kind : K
  st : Op
  late : Bool
  deriving DecidableEq, Repr

/-- 全体。`reg`: 端末が登録済み。`stopped`: 家の停止。`onD`・`onA`: 機能（direct・ask の側）の ON。 -/
structure W where
  reg : Bool
  stopped : Bool
  onD : Bool
  onA : Bool
  fin : List Done
  cur : Option Cur
  deriving DecidableEq, Repr

/-- 操作。`claim` は端末の受け取り、`result i ok` は端末の結果（ok=false は端末で拒否）。
`toggleD`・`toggleA` は機能の ON/OFF の切り替え、`register` は登録（置き換え）、`unregister` は取消、
`tick` はいまの段の期限が過ぎる、`restart` は BFF の再起動。 -/
inductive Ev
  | create (k : K)
  | approve (i : Nat)
  | cancel (i : Nat)
  | claim
  | result (i : Nat) (ok : Bool)
  | stop
  | resume
  | toggleD
  | toggleA
  | register
  | unregister
  | tick
  | restart
  deriving DecidableEq, Repr

/-- 操作の結果。`got i` は端末に依頼 i を渡した。 -/
inductive Res
  | ok | noDevice | stopped | featureOff | busy | notWaiting | notRunning | none_ | unauth | empty
  | got (i : Nat)
  deriving DecidableEq, Repr

/-- 決まり 3・4: 期限を過ぎた未完了は、見た時に終える（確認待ち・配達待ちは期限切れ、実行中は結果不明）。 -/
def norm (w : W) : W :=
  match w.cur with
  | some c =>
    if c.late then
      { w with fin := w.fin ++ [if c.st = .running then .unknown else .expired], cur := none }
    else w
  | none => w

/-- 確認待ち・配達待ちを取消にし、実行中を結果不明にする（登録の取消・置き換え）。 -/
def dropAll (w : W) : W :=
  match w.cur with
  | some c => { w with fin := w.fin ++ [if c.st = .running then .unknown else .cancelled], cur := none }
  | none => w

/-- 確認待ち・配達待ちだけを取消にする（家の停止、`p` に当たる機能の OFF）。実行中は呼び戻せない。 -/
def cancelWaiting (w : W) (p : K → Bool) : W :=
  match w.cur with
  | some c => if c.st ≠ .running ∧ p c.kind then { w with fin := w.fin ++ [.cancelled], cur := none } else w
  | none => w

def featureOn (w : W) : K → Bool
  | .direct => w.onD
  | .ask => w.onA

/-- 番号 i の依頼が対象の状態でない時の答え: 番号 i の依頼があれば `r`（確認待ちでない・実行中でない）、無ければ `none_`。
`n` はある依頼の数。 -/
def miss (r : Res) (i n : Nat) : Res := if i < n then r else .none_

theorem miss_eq (r : Res) (i n : Nat) (z : Res) : miss r i n = z ↔ (i < n ∧ r = z) ∨ (¬ i < n ∧ Res.none_ = z) := by
  unfold miss; by_cases h : i < n <;> simp [h]

def step (w : W) : Ev → W × Res
  | .create k =>
    let v := norm w
    if !v.reg then (v, .noDevice)
    else if v.stopped then (v, .stopped)
    else if !featureOn v k then (v, .featureOff)
    else if v.cur.isSome then (v, .busy)
    else ({ v with cur := some ⟨k, if k = .ask then .awaiting else .pending, false⟩ }, .ok)
  | .approve i =>
    let v := norm w
    match v.cur with
    | some c =>
      if i = v.fin.length ∧ c.st = .awaiting then ({ v with cur := some { c with st := .pending, late := false } }, .ok)
      else (v, miss .notWaiting i (v.fin.length + 1))
    | none => (v, miss .notWaiting i v.fin.length)
  | .cancel i =>
    let v := norm w
    match v.cur with
    | some c =>
      if i = v.fin.length ∧ c.st = .awaiting then ({ v with fin := v.fin ++ [.cancelled], cur := none }, .ok)
      else (v, miss .notWaiting i (v.fin.length + 1))
    | none => (v, miss .notWaiting i v.fin.length)
  | .claim =>
    let v := norm w
    if !v.reg then (v, .unauth)
    else if v.stopped then (v, .empty)
    else
      match v.cur with
      | some c =>
        if c.st = .pending then ({ v with cur := some { c with st := .running, late := false } }, .got v.fin.length)
        else (v, .empty)
      | none => (v, .empty)
  | .result i ok =>
    let v := norm w
    if !v.reg then (v, .unauth)
    else
      match v.cur with
      | some c =>
        if i = v.fin.length ∧ c.st = .running then
          ({ v with fin := v.fin ++ [if ok then .done else .refused], cur := none }, .ok)
        else (v, miss .notRunning i (v.fin.length + 1))
      | none => (v, miss .notRunning i v.fin.length)
  | .stop => ({ cancelWaiting (norm w) (fun _ => true) with stopped := true }, .ok)
  | .resume => ({ w with stopped := false }, .ok)
  | .toggleD =>
    let v := norm w
    if v.onD then ({ cancelWaiting v (· = .direct) with onD := false }, .ok) else ({ v with onD := true }, .ok)
  | .toggleA =>
    let v := norm w
    if v.onA then ({ cancelWaiting v (· = .ask) with onA := false }, .ok) else ({ v with onA := true }, .ok)
  | .register => ({ dropAll (norm w) with reg := true }, .ok)
  | .unregister => ({ dropAll (norm w) with reg := false }, .ok)
  | .tick =>
    match w.cur with
    | some c => ({ w with cur := some { c with late := true } }, .ok)
    | none => (w, .ok)
  | .restart => (dropAll (norm w), .ok)

/-- 既定: 未登録・停止していない・機能は全部 OFF。 -/
def init : W := ⟨false, false, false, false, [], none⟩

def run (w : W) : List Ev → W
  | [] => w
  | e :: es => run (step w e).1 es

/-! ## 性質 -/

/-- 不変条件（決まり 5・6 と登録）: 停止中・機能 OFF の時は、その確認待ち・配達待ちが無い。未登録なら未完了が無い。 -/
def Good (w : W) : Prop :=
  (w.reg = false → w.cur = none) ∧
    ∀ c, w.cur = some c → c.st ≠ .running →
      w.stopped = false ∧ featureOn w c.kind = true

theorem good_init : Good init := by
  simp [Good, init]

/-- 状態を有限の部分（`fin` 以外）で全部場合分けする。 -/
macro "cases_w " x:ident : tactic =>
  `(tactic| (
    obtain ⟨reg, stopped, onD, onA, fin, cur⟩ := $x
    rcases cur with _ | ⟨k, st, late⟩ <;>
    cases reg <;> cases stopped <;> cases onD <;> cases onA <;>
    (try cases k) <;> (try cases st) <;> (try cases late)))

/-- 依頼番号 `j` を持つ操作: `j` が未完了の番号（終わった数）かどうかで分けてから `cases_w`。 -/
macro "cases_wi " x:ident j:ident : tactic =>
  `(tactic| (
    obtain ⟨reg, stopped, onD, onA, fin, cur⟩ := $x
    by_cases hj : $j = fin.length <;> (try subst hj) <;>
    rcases cur with _ | ⟨k, st, late⟩ <;>
    cases reg <;> cases stopped <;> cases onD <;> cases onA <;>
    (try cases k) <;> (try cases st) <;> (try cases late)))

/-- `cases_w`・`cases_wi` の後を閉じる。 -/
macro "close" : tactic =>
  `(tactic| (simp_all [step, norm, dropAll, cancelWaiting, Good, featureOn, miss_eq] <;> omega))

/-- 操作ごとに場合分けして閉じる。 -/
macro "each " e:ident x:ident : tactic =>
  `(tactic| (cases $e:ident with
    | approve j => cases_wi $x j <;> close
    | cancel j => cases_wi $x j <;> close
    | result j ok => cases ok <;> cases_wi $x j <;> close
    | create k => cases k <;> cases_w $x <;> close
    | _ => cases_w $x <;> close))

set_option maxHeartbeats 4000000 in
/-- 規則（決まり 5・6、登録の取消）: どの操作の後も `Good`。 -/
theorem good_step (w : W) (e : Ev) (h : Good w) : Good (step w e).1 := by
  each e w

theorem good_run (w : W) (es : List Ev) (h : Good w) : Good (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (good_step w e h)

set_option maxHeartbeats 4000000 in
/-- 決まり 7: 終わった依頼の並びは、どの操作でも後ろに足されるだけ（終わった依頼は変わらない）。 -/
theorem fin_grows (w : W) (e : Ev) : ∃ ys, (step w e).1.fin = w.fin ++ ys := by
  each e w

theorem fin_grows_run (w : W) (es : List Ev) : ∃ ys, (run w es).fin = w.fin ++ ys := by
  induction es generalizing w with
  | nil => exact ⟨[], by simp [run]⟩
  | cons e es ih =>
    obtain ⟨a, ha⟩ := fin_grows w e
    obtain ⟨b, hb⟩ := ih (step w e).1
    exact ⟨a ++ b, by simp [run, hb, ha]⟩

/-- 決まり 7: 終わった依頼 i の状態は、その後どの操作の並びでも同じ。 -/
theorem final_stays (w : W) (es : List Ev) (i : Nat) (d : Done) (h : w.fin[i]? = some d) :
    (run w es).fin[i]? = some d := by
  obtain ⟨ys, hy⟩ := fin_grows_run w es
  rw [hy, List.getElem?_append_left (List.getElem?_eq_some_iff.mp h).1]
  exact h

/-- 受付（受付で断る条件）: 依頼を作れるのは、登録済み・停止していない・その機能が ON・未完了が無い時だけ。 -/
theorem create_ok (w : W) (k : K) :
    (step w (.create k)).2 = .ok ↔
      (norm w).reg = true ∧ (norm w).stopped = false ∧ featureOn (norm w) k = true ∧ (norm w).cur = none := by
  cases k <;> cases_w w <;> close

/-- 決まり 1: 端末に渡すのは、配達待ちで期限内の依頼だけ（家の停止中・未登録なら渡さない）。 -/
theorem claim_got (w : W) (i : Nat) :
    (step w .claim).2 = .got i ↔
      w.reg = true ∧ w.stopped = false ∧ i = w.fin.length ∧
        ∃ c, w.cur = some c ∧ c.st = .pending ∧ c.late = false := by
  cases_wi w i <;> close

/-- 決まり 4: 結果を受け取るのは、実行中で結果の期限内の依頼だけ。 -/
theorem result_ok (w : W) (i : Nat) (ok : Bool) :
    (step w (.result i ok)).2 = .ok ↔
      w.reg = true ∧ i = w.fin.length ∧ ∃ c, w.cur = some c ∧ c.st = .running ∧ c.late = false := by
  cases ok <;> cases_wi w i <;> close

/-- 決まり 6: 許可は確認待ちで期限内の依頼にだけ効く。 -/
theorem approve_ok (w : W) (i : Nat) :
    (step w (.approve i)).2 = .ok ↔
      i = w.fin.length ∧ ∃ c, w.cur = some c ∧ c.st = .awaiting ∧ c.late = false := by
  cases_wi w i <;> close

/-- 「依頼 i はもう端末に渡せない」: 終わったか、いま実行中か、期限を過ぎた未完了。 -/
def Gone (i : Nat) (w : W) : Prop :=
  i < w.fin.length ∨ (i = w.fin.length ∧ ∃ c, w.cur = some c ∧ (c.st = .running ∨ c.late = true))

/-- `Gone` を開いて閉じる。 -/
macro "close_gone" : tactic =>
  `(tactic| (simp_all [Gone, step, norm, dropAll, cancelWaiting, featureOn, miss_eq] <;> omega))


set_option maxHeartbeats 4000000 in
theorem gone_step (w : W) (e : Ev) (i : Nat) (h : Gone i w) : Gone i (step w e).1 := by
  obtain ⟨ys, hy⟩ := fin_grows w e
  rcases h with h | ⟨rfl, c, hc, hs⟩
  · exact Or.inl (by rw [hy]; simp; omega)
  · -- 依頼 i（= 終わった数）は未完了で、実行中か期限切れ。
    clear hy
    obtain ⟨reg, stopped, onD, onA, fin, cur⟩ := w
    simp only at hc; subst hc
    obtain ⟨k, st, late⟩ := c
    simp only at hs
    cases e with
    | approve j => by_cases hj : j = fin.length <;> (try subst hj) <;> cases reg <;> cases stopped <;> cases onD <;> cases onA <;> cases k <;> cases st <;> cases late <;> close_gone
    | cancel j => by_cases hj : j = fin.length <;> (try subst hj) <;> cases reg <;> cases stopped <;> cases onD <;> cases onA <;> cases k <;> cases st <;> cases late <;> close_gone
    | result j ok => cases ok <;> by_cases hj : j = fin.length <;> (try subst hj) <;> cases reg <;> cases stopped <;> cases onD <;> cases onA <;> cases k <;> cases st <;> cases late <;> close_gone
    | create k' => cases k' <;> cases reg <;> cases stopped <;> cases onD <;> cases onA <;> cases k <;> cases st <;> cases late <;> close_gone
    | _ => cases reg <;> cases stopped <;> cases onD <;> cases onA <;> cases k <;> cases st <;> cases late <;> close_gone

theorem gone_run (w : W) (es : List Ev) (i : Nat) (h : Gone i w) : Gone i (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (gone_step w e i h)

theorem gone_no_claim (w : W) (i : Nat) (h : Gone i w) : (step w .claim).2 ≠ .got i := by
  intro hg
  obtain ⟨_, _, hi, c, hc, hp, hl⟩ := (claim_got w i).mp hg
  rcases h with h | ⟨_, c', hc', hs⟩
  · omega
  · rw [hc] at hc'; cases hc'; rcases hs with hs | hs <;> simp_all

/-- 決まり 1: 端末に渡した依頼は、その後どの操作の並びの後でも、もう一度は渡さない。 -/
theorem claim_once (w : W) (i : Nat) (es : List Ev) (h : (step w .claim).2 = .got i) :
    (step (run (step w .claim).1 es) .claim).2 ≠ .got i := by
  obtain ⟨_, _, hi, c, hc, hp, _⟩ := (claim_got w i).mp h
  apply gone_no_claim
  apply gone_run
  right
  refine ⟨?_, ⟨{ c with st := .running, late := false }, ?_, Or.inl rfl⟩⟩ <;>
    obtain ⟨reg, stopped, onD, onA, fin, cur⟩ := w <;> simp_all [step, norm]

/-- 決まり 3: 期限（tick）の時に未完了だった依頼は、その後どの順で操作しても端末に渡さない。 -/
theorem late_never_claimed (w : W) (es : List Ev) (h : w.cur.isSome) :
    (step (run (step w .tick).1 es) .claim).2 ≠ .got w.fin.length := by
  apply gone_no_claim
  apply gone_run
  obtain ⟨reg, stopped, onD, onA, fin, cur⟩ := w
  cases cur with
  | none => simp at h
  | some c => exact Or.inr ⟨by simp [step], { c with late := true }, by simp [step], Or.inr rfl⟩

/-! ## 操作の並び（実装照合用）
端末を登録し、機能を両方 ON にした状態から、長さ 4 までの並びを全て出す。 -/

def events : List (String × Ev) :=
  [("C", .create .direct), ("A", .create .ask), ("P0", .approve 0), ("P1", .approve 1), ("X0", .cancel 0),
   ("K", .claim), ("D0", .result 0 true), ("D1", .result 1 true), ("F0", .result 0 false),
   ("S", .stop), ("U", .resume), ("M", .toggleD), ("Q", .toggleA), ("G", .register), ("N", .unregister),
   ("T", .tick), ("R", .restart)]

def ready : W := ⟨true, false, true, true, [], none⟩

def resName : Res → String
  | .ok => "ok" | .noDevice => "no_device" | .stopped => "stopped" | .featureOff => "feature_off"
  | .busy => "busy" | .notWaiting => "not_waiting" | .notRunning => "not_running" | .none_ => "none"
  | .unauth => "unauth" | .empty => "empty" | .got i => s!"got{i}"

def doneName : Done → String
  | .done => "D" | .refused => "F" | .unknown => "U" | .expired => "E" | .cancelled => "X"

def opName : Op → String
  | .awaiting => "a" | .pending => "p" | .running => "r"

def bit (b : Bool) : String := if b then "1" else "0"

/-- 1 行: 並び、各操作の結果、最後に見た時（期限切れを反映）の登録・停止・機能 2 つ・各依頼の状態。 -/
def line (name res : String) (w : W) : String :=
  let v := norm w
  let sts := String.join (v.fin.map doneName) ++ (match v.cur with | some c => opName c.st | none => "")
  s!"{name} {res} {bit v.reg}{bit v.stopped}{bit v.onD}{bit v.onA} {if sts.isEmpty then "-" else sts}"

partial def walk (depth : Nat) (name res : String) (w : W) : IO Unit := do
  if depth = 0 then return
  for (n, e) in events do
    let (w', r) := step w e
    let name' := if name.isEmpty then n else s!"{name}.{n}"
    let res' := if res.isEmpty then resName r else s!"{res}.{resName r}"
    IO.println (line name' res' w')
    walk (depth - 1) name' res' w'

def main : IO Unit := walk 4 "" "" ready
