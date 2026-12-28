/-!
# 買い物代行の模擬店: 「店の確認」と「注文の承認」のモデル (BOXP-1296)

仕様（Obsidian の Projects/kohako-shopping-delegation/spec.md「決まり」A・B）から起こした規則。実装の写しではない。
店 1 つ・品 1 つ。規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:       `lean ShoppingModel.lean`
- 操作の並びの生成: `lean --run ShoppingModel.lean | gzip -n > cases.txt.gz`
-/

set_option linter.unusedVariables false

/-- 注文案の状態（案づくり・確定中は 1 つの操作の中で終わるので、操作の後には残らない）。 -/
inductive OS | awaiting | approved | placed | unknown | cancelled
  deriving DecidableEq, Repr

/-- 店の確認の記録。`ok k v`: 段 1〜k を、規約の版 v を見て承認した。 -/
inductive Conf | none | ok (k v : Nat) | lapsed
  deriving DecidableEq, Repr

/-- 台帳と模擬店の状態。
`terms`・`price`: 模擬店の規約・最終確認画面の版（変わるたびに 1 増える）。
`refusing`: 模擬店が 403/CAPTCHA を返す。`drop`: 次の申込のあと完了画面を返さずに切れる。
`order`: 今の注文案の状態と、承認の対象として読んだ最終確認画面の版。
`carts`・`submits`: 模擬店がカートを作った回数・申込を受けた回数（観測用）。 -/
structure W where
  conf : Conf
  terms : Nat
  price : Nat
  refusing : Bool
  drop : Bool
  stopped : Bool
  order : Option (OS × Nat)
  carts : Nat
  submits : Nat
  deriving DecidableEq, Repr

def init : W :=
  { conf := .none, terms := 0, price := 0, refusing := false, drop := false, stopped := false,
    order := none, carts := 0, submits := 0 }

/-- 操作。本人: `confirm k`（段 1〜k を承認）・`withdraw`・`approve`・`reject`・`stop`・`resume`・
`resolve b`（結果不明に「成立」b=true／「不成立」b=false）。コハコ: `request`（品を頼む）。
注文係: `commit`（確定の手順）。模擬店（試験から）: `priceChange`・`termsChange`・`refuse`・`dropNext`。
`expire`: 11 分たつ。`restart`: 台帳の再起動。 -/
inductive Ev
  | confirm (k : Nat)
  | withdraw
  | request
  | approve
  | reject
  | commit
  | priceChange
  | termsChange
  | refuse
  | dropNext
  | expire
  | stop
  | resume
  | restart
  | resolve (placed : Bool)
  deriving DecidableEq, Repr

inductive Res
  | ok | confirmed | stopped | termsUnreadable | withdrawn | noStoreCheck | stageNotConfirmed
  | storeRefused | storeCheckRequired | storeCheckLapsed | busy | unknownPending | awaiting
  | approved | notAwaiting | rejected | notPending | notApproved | changed | placed | unknown
  | resolved | notUnknown
  deriving DecidableEq, Repr

/-- 承認待ち・承認済み（中止・期限・停止で中止になるもの）。 -/
def pending : Option (OS × Nat) → Bool
  | some (.awaiting, _) | some (.approved, _) => true
  | _ => false

/-- 注文案を中止にする（承認待ち・承認済みだけ）。 -/
def cancelPending (o : Option (OS × Nat)) : Option (OS × Nat) :=
  match o with
  | some (.awaiting, s) | some (.approved, s) => some (.cancelled, s)
  | o => o

/-- 決まり 10: 注文案を頼む。店に触れる前に、停止・未完了・店の確認の段を見る。触れたら規約を読み直す（決まり 7・8）。 -/
def request (w : W) : W × Res :=
  if w.stopped then (w, .stopped)
  else match w.order with
    | some (.unknown, _) => (w, .unknownPending)
    | some (.awaiting, _) | some (.approved, _) => (w, .busy)
    | _ =>
      match w.conf with
      | .ok k v =>
        if k < 2 then (w, .stageNotConfirmed)
        else if w.refusing then ({ w with conf := .lapsed }, .storeRefused)
        else if v ≠ w.terms then ({ w with conf := .lapsed }, .storeCheckRequired)
        else ({ w with order := some (.awaiting, w.price), carts := w.carts + 1 }, .awaiting)
      | _ => (w, .noStoreCheck)

/-- 決まり 13〜15: 確定の手順。店の確認（段 3）→ 規約 → 読み直し → 偽 Link（承認）→ 確定中を保存 → 申込。 -/
def commit (w : W) : W × Res :=
  match w.order with
  | some (.approved, seen) =>
    if w.stopped then (w, .stopped)
    else match w.conf with
      | .ok k v =>
        if k < 3 then ({ w with order := some (.cancelled, seen) }, .storeCheckLapsed)
        else if w.refusing then ({ w with conf := .lapsed, order := some (.cancelled, seen) }, .storeRefused)
        else if v ≠ w.terms then ({ w with conf := .lapsed, order := some (.cancelled, seen) }, .storeCheckLapsed)
        else if seen ≠ w.price then ({ w with order := some (.awaiting, w.price) }, .changed)
        else if w.drop then ({ w with drop := false, order := some (.unknown, seen), submits := w.submits + 1 }, .unknown)
        else ({ w with order := some (.placed, seen), submits := w.submits + 1 }, .placed)
      | _ => ({ w with order := some (.cancelled, seen) }, .storeCheckLapsed)
  | _ => (w, .notApproved)

def step (w : W) : Ev → W × Res
  | .confirm k =>
    if w.stopped then (w, .stopped)
    else if w.refusing then (w, .termsUnreadable)
    else ({ w with conf := .ok k w.terms }, .confirmed)
  | .withdraw =>
    match w.conf with
    | .ok _ _ => ({ w with conf := .lapsed }, .withdrawn)
    | _ => (w, .noStoreCheck)
  | .request => request w
  | .approve =>
    match w.order with
    | some (.awaiting, s) => ({ w with order := some (.approved, s) }, .approved)
    | _ => (w, .notAwaiting)
  | .reject => if pending w.order then ({ w with order := cancelPending w.order }, .rejected) else (w, .notPending)
  | .commit => commit w
  | .priceChange => ({ w with price := w.price + 1 }, .ok)
  | .termsChange => ({ w with terms := w.terms + 1 }, .ok)
  | .refuse => ({ w with refusing := true }, .ok)
  | .dropNext => ({ w with drop := true }, .ok)
  | .expire => ({ w with order := cancelPending w.order }, .ok)
  | .stop => ({ w with stopped := true, order := cancelPending w.order }, .ok)
  | .resume => ({ w with stopped := false }, .ok)
  | .restart => (w, .ok)
  | .resolve b =>
    match w.order with
    | some (.unknown, s) => ({ w with order := some (if b then .placed else .cancelled, s) }, .resolved)
    | _ => (w, .notUnknown)

def run (w : W) : List Ev → W
  | [] => w
  | e :: es => run (step w e).1 es

/-! ## 仕様の性質 -/

/-- 店の確認が有効で、その段を含む（決まり 6）。 -/
def Valid (w : W) (stage : Nat) : Prop := ∃ k, w.conf = .ok k w.terms ∧ stage ≤ k

-- 証明の進め方: 状態（店の確認・注文案・停止・拒否）と操作を全て場合分けし、簡約して条件を分ける。
set_option hygiene false in
macro "crush" : tactic => `(tactic| (
  obtain ⟨conf, terms, price, refusing, drop, stopped, order, carts, submits⟩ := w
  rcases order with _ | ⟨os, s0⟩ <;> (try cases os) <;> cases conf <;> cases stopped <;> cases refusing <;>
  rcases e with k | _ | _ | _ | _ | _ | _ | _ | _ | _ | _ | _ | _ | _ | (_ | _) <;>
  simp_all [step, request, commit, cancelPending, pending, Valid] <;>
  grind))

/-- 決まり 9・10: 模擬店がカートを作るのは `request` だけで、停止中でなく、断られておらず、
店の確認が今の規約で段 2 を含み、同じ品の未完了がないとき。カートは 1 回ずつ。 -/
theorem cart_needs_store_check (w : W) (e : Ev) (h : (step w e).1.carts ≠ w.carts) :
    e = .request ∧ w.stopped = false ∧ w.refusing = false ∧ Valid w 2 ∧ pending w.order = false
    ∧ (∀ s, w.order ≠ some (.unknown, s)) ∧ (step w e).1.carts = w.carts + 1 := by
  crush

/-- 決まり 12〜15: 申込は `commit` だけで、そのとき注文は承認済み・読み直した版が承認した版と同じ・
店の確認が今の規約で段 3 を含み、停止中でも断られてもいない。申込は 1 回ずつ。 -/
theorem submit_needs_approval (w : W) (e : Ev) (h : (step w e).1.submits ≠ w.submits) :
    e = .commit ∧ w.order = some (.approved, w.price) ∧ w.stopped = false ∧ w.refusing = false
    ∧ Valid w 3 ∧ (step w e).1.submits = w.submits + 1 := by
  crush

/-- 決まり 12: 承認済みになるのは、承認待ちへの本人の `approve` だけ（読み直しで違えば承認待ちへ戻る）。 -/
theorem approved_only_by_owner (w : W) (e : Ev) (s : Nat)
    (h : (step w e).1.order = some (.approved, s)) (hw : w.order ≠ some (.approved, s)) :
    e = .approve ∧ w.order = some (.awaiting, s) := by
  crush

/-- 決まり 13: 読み直しで版が違えば、申込をせず承認待ちへ戻り、新しい版が承認の対象になる。 -/
theorem changed_needs_new_approval (w : W) (h : (step w .commit).2 = .changed) :
    (step w .commit).1.order = some (.awaiting, w.price) ∧ (step w .commit).1.submits = w.submits := by
  have e := Ev.commit; crush

/-- 決まり 16: 結果不明は、本人の `resolve` 以外のどの操作でも変わらず、申込も起きない。 -/
theorem unknown_until_owner (w : W) (e : Ev) (s : Nat) (h : w.order = some (.unknown, s))
    (he : ∀ b, e ≠ .resolve b) : (step w e).1.order = some (.unknown, s) ∧ (step w e).1.submits = w.submits := by
  crush

/-- 決まり 18: 申込済み・中止は、新しい注文案（`request`）以外では変わらない。 -/
theorem final_stays (w : W) (e : Ev) (os' : OS) (s : Nat) (h : w.order = some (os', s))
    (hos : os' = .placed ∨ os' = .cancelled) (he : e ≠ .request) : (step w e).1.order = some (os', s) := by
  rcases hos with rfl | rfl <;> crush

/-- 決まり 17: 停止スイッチの後は承認待ち・承認済みが残らない。停止中はカートも申込も起きない。 -/
theorem stop_cancels (w : W) : pending (step w .stop).1.order = false ∧ (step w .stop).1.stopped = true := by
  have e := Ev.stop; crush

theorem stopped_no_touch (w : W) (e : Ev) (h : w.stopped = true) :
    (step w e).1.carts = w.carts ∧ (step w e).1.submits = w.submits := by
  constructor
  · apply Classical.byContradiction; intro hc; have := cart_needs_store_check w e hc; simp_all
  · apply Classical.byContradiction; intro hc; have := submit_needs_approval w e hc; simp_all

/-- 決まり 8: 断られている間はカートも申込も起きない。断られた結果を返したら、店の確認は失効している。 -/
theorem refused_no_touch (w : W) (e : Ev) (h : w.refusing = true) :
    (step w e).1.carts = w.carts ∧ (step w e).1.submits = w.submits := by
  constructor
  · apply Classical.byContradiction; intro hc; have := cart_needs_store_check w e hc; simp_all
  · apply Classical.byContradiction; intro hc; have := submit_needs_approval w e hc; simp_all

theorem refused_lapses (w : W) (e : Ev) (h : (step w e).2 = .storeRefused) :
    (step w e).1.conf = .lapsed ∧ pending (step w e).1.order = false := by
  crush

/-- 決まり 7: 規約が承認時から変わっていれば、カートも申込も起きない。 -/
theorem terms_change_no_touch (w : W) (e : Ev) (k v : Nat) (hc : w.conf = .ok k v) (hv : v ≠ w.terms) :
    (step w e).1.carts = w.carts ∧ (step w e).1.submits = w.submits := by
  constructor
  · apply Classical.byContradiction; intro h; have := cart_needs_store_check w e h; obtain ⟨_, _, _, ⟨k', hk, _⟩, _⟩ := this; simp_all
  · apply Classical.byContradiction; intro h; have := submit_needs_approval w e h; obtain ⟨_, _, _, _, ⟨k', hk, _⟩, _⟩ := this; simp_all

/-! ## 並びの全体: 1 つの注文案につき申込は高々 1 回 -/

def pendingN (o : Option (OS × Nat)) : Nat := if pending o then 1 else 0

/-- 申込の数と、承認待ち・承認済みの案の数の和は、カートを作った数を超えない。 -/
def OrderInv (w : W) : Prop := w.submits + pendingN w.order ≤ w.carts

theorem inv_init : OrderInv init := by simp [OrderInv, init, pendingN, pending]

theorem inv_step (w : W) (e : Ev) (h : OrderInv w) : OrderInv (step w e).1 := by
  unfold OrderInv pendingN at *; crush

theorem inv_run (w : W) (es : List Ev) (h : OrderInv w) : OrderInv (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (inv_step w e h)

theorem submits_le_carts (es : List Ev) : (run init es).submits ≤ (run init es).carts := by
  have := inv_run init es inv_init; unfold OrderInv at this; omega

/-! ## 操作の並び（実装照合用） -/

def events : List (String × Ev) :=
  [("C1", .confirm 1), ("C2", .confirm 2), ("C3", .confirm 3), ("W", .withdraw), ("D", .request),
   ("A", .approve), ("R", .reject), ("X", .commit), ("P", .priceChange), ("T", .termsChange),
   ("B", .refuse), ("K", .dropNext), ("E", .expire), ("S", .stop), ("O", .resume), ("Q", .restart),
   ("Y", .resolve true), ("Z", .resolve false)]

def resName : Res → String
  | .ok => "ok" | .confirmed => "confirmed" | .stopped => "stopped" | .termsUnreadable => "terms_unreadable"
  | .withdrawn => "withdrawn" | .noStoreCheck => "no_store_check" | .stageNotConfirmed => "stage_not_confirmed"
  | .storeRefused => "store_refused" | .storeCheckRequired => "store_check_required"
  | .storeCheckLapsed => "store_check_lapsed" | .busy => "busy" | .unknownPending => "unknown_pending"
  | .awaiting => "awaiting" | .approved => "approved" | .notAwaiting => "not_awaiting" | .rejected => "rejected"
  | .notPending => "not_pending" | .notApproved => "not_approved" | .changed => "changed" | .placed => "placed"
  | .unknown => "unknown" | .resolved => "resolved" | .notUnknown => "not_unknown"

def confName : Conf → String
  | .none => "none" | .ok k _ => s!"ok{k}" | .lapsed => "lapsed"

def osName : Option (OS × Nat) → String
  | none => "-"
  | some (o, _) => match o with
    | .awaiting => "awaiting" | .approved => "approved" | .placed => "placed" | .unknown => "unknown"
    | .cancelled => "cancelled"

def bit (b : Bool) : String := if b then "1" else "0"

/-- 1 行: 並び、各操作の結果、最後の状態（店の確認・注文案・カート数・申込数・停止）。 -/
def line (name res : String) (w : W) : String :=
  s!"{name} {res} {confName w.conf} {osName w.order} {w.carts} {w.submits} {bit w.stopped}"

partial def walk (depth : Nat) (name res : String) (w : W) : IO Unit := do
  if depth = 0 then return
  for (n, e) in events do
    let (w', r) := step w e
    let name' := if name.isEmpty then n else s!"{name}.{n}"
    let res' := if res.isEmpty then resName r else s!"{res}.{resName r}"
    IO.println (line name' res' w')
    walk (depth - 1) name' res' w'

/-- 長さ 4 までの全ての並び（18 操作）と、「C3.D.A」（確定まで承認した店で承認済みの注文案）の後ろに
長さ 3 までの全ての並び。 -/
def main : IO Unit := do
  walk 4 "" "" init
  let pre := [("C3", Ev.confirm 3), ("D", Ev.request), ("A", Ev.approve)]
  let (w, name, res) := pre.foldl (fun (w, n, r) (s, e) =>
    let (w', x) := step w e
    (w', (if n.isEmpty then s else s!"{n}.{s}"), (if r.isEmpty then resName x else s!"{r}.{resName x}"))) (init, "", "")
  walk 3 name res w
