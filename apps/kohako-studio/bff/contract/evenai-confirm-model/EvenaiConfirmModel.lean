/-!
# Even AI からの「声の確認」（ツール操作の承認）のモデル (BOXP-1302)

仕様（Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md「決まり」）から起こした規則。実装の写しではない。
Even の会話 1 つ・承認待ち 1 つ。規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。
Lean 本体だけを使う。

- 証明の検査:       `lean EvenaiConfirmModel.lean`
- 操作の並びの生成: `lean --run EvenaiConfirmModel.lean | gzip -n -9 > cases.txt.gz`
-/

set_option linter.unusedVariables false

/-- 今の承認待ちに対する確認番号。`live k`: 有効で、番号の誤りが k 回。`dead`: 失効（同じ承認待ちには出し直さない）。 -/
inductive Code | none | live (wrong : Nat) | dead
  deriving DecidableEq, Repr

/-- 誤りの上限（仕様の仮の値 V3）。 -/
def maxWrong : Nat := 3

/-- 門と模擬の家の状態。
`enabled`: 門のスイッチ（既定は無効）。`ap`: Even の依頼に承認待ちがある。
`other`: 別の会話で「一度だけ許可」した操作が実行中（既存の台帳の排他）。
`asks`: 承認待ちが起きた数。`onces`・`denies`: Hermes へ届いた「一度だけ許可」・拒否の数。
`forwards`: Even の発言が通常の発言として家へ受け付けられた数。 -/
structure W where
  enabled : Bool
  ap : Bool
  code : Code
  other : Bool
  asks : Nat
  onces : Nat
  denies : Nat
  forwards : Nat
  deriving DecidableEq, Repr

def init : W :=
  { enabled := false, ap := false, code := .none, other := false, asks := 0, onces := 0, denies := 0, forwards := 0 }

/-- 操作。配備: `enable`・`disable`（門を入れ直す）・`restart`。Hermes: `ask e`（Even の依頼が承認を求める。
e=true は眼鏡に全文を出せて、Even がまだ返事を待っている）・`gone`（承認待ちが消える: run の終了・停止・Hermes の期限）。
Even の発言: `sayOk`（「承認」＋最後に出た番号）・`sayWrong`（「承認」＋違う番号）・`sayDeny`（「拒否」）・`sayOther`。
家の画面: `homeOnce`・`homeDeny`。`expire`: 番号の期限が過ぎる。`otherStart`・`otherEnd`: 別の会話の許可済み操作。 -/
inductive Ev
  | enable | disable | restart
  | ask (eligible : Bool)
  | gone
  | sayOk | sayWrong | sayDeny | sayOther
  | homeOnce | homeDeny
  | expire
  | otherStart | otherEnd
  deriving DecidableEq, Repr

inductive Res
  | ok | prompt | home | ignored | approved | operationRunning | noPending | wrong | locked | denied
  | reminder | busy | forwarded | notPending
  deriving DecidableEq, Repr

def isLive : Code → Bool
  | .live _ => true
  | _ => false

/-- 有効な番号を失効にする（それ以外はそのまま）。 -/
def kill : Code → Code
  | .live _ => .dead
  | c => c

/-- 決まり 9・1: 通常の発言の扱い。番号が有効な間は送らずに確認を出し直す。なければ今までどおり家へ送る
（Even の依頼が承認待ちなら家が busy で断る）。 -/
def other (w : W) : W × Res :=
  if isLive w.code then (w, .reminder)
  else if w.ap then (w, .busy)
  else ({ w with forwards := w.forwards + 1 }, .forwarded)

def step (w : W) : Ev → W × Res
  | .enable => ({ w with enabled := true, code := kill w.code }, .ok)
  | .disable => ({ w with enabled := false, code := kill w.code }, .ok)
  | .restart => ({ w with code := kill w.code }, .ok)
  | .ask e =>
    if w.ap then (w, .ignored)
    else if w.enabled && e then ({ w with ap := true, code := .live 0, asks := w.asks + 1 }, .prompt)
    else ({ w with ap := true, code := .none, asks := w.asks + 1 }, .home)
  | .gone => ({ w with ap := false, code := .none }, .ok)
  | .sayOk =>
    if !w.enabled then other w
    else match w.code with
      | .live _ =>
        if w.other then ({ w with code := .dead }, .operationRunning)
        else ({ w with ap := false, code := .none, onces := w.onces + 1 }, .approved)
      | _ => (w, .noPending)
  | .sayWrong =>
    if !w.enabled then other w
    else match w.code with
      | .live k => if k + 1 < maxWrong then ({ w with code := .live (k + 1) }, .wrong) else ({ w with code := .dead }, .locked)
      | _ => (w, .noPending)
  | .sayDeny =>
    if !w.enabled then other w
    else match w.code with
      | .live _ => ({ w with ap := false, code := .none, denies := w.denies + 1 }, .denied)
      | _ => (w, .noPending)
  | .sayOther => other w
  | .homeOnce =>
    if !w.ap then (w, .notPending)
    else if w.other then (w, .operationRunning)
    else ({ w with ap := false, code := .none, onces := w.onces + 1 }, .ok)
  | .homeDeny =>
    if !w.ap then (w, .notPending)
    else ({ w with ap := false, code := .none, denies := w.denies + 1 }, .ok)
  | .expire => ({ w with code := kill w.code }, .ok)
  | .otherStart => ({ w with other := true }, .ok)
  | .otherEnd => ({ w with other := false }, .ok)

def run (w : W) : List Ev → W
  | [] => w
  | e :: es => run (step w e).1 es

/-! ## 仕様の性質 -/

/-- Even の発言（4 種）。 -/
def isSay : Ev → Bool
  | .sayOk | .sayWrong | .sayDeny | .sayOther => true
  | _ => false

def apN (b : Bool) : Nat := if b then 1 else 0

/-- 到達できる状態で常に成り立つこと: 番号（有効・失効）があるなら承認待ちがある。有効な番号は門が有効で誤りが上限未満。
許可・拒否と残っている承認待ちの和は、起きた承認待ちの数を超えない。 -/
def GateInv (w : W) : Prop :=
  (w.code ≠ .none → w.ap = true) ∧ (∀ k, w.code = .live k → w.enabled = true ∧ k < maxWrong)
  ∧ w.onces + w.denies + apN w.ap ≤ w.asks

-- 証明の進め方: 状態（スイッチ・承認待ち・番号・排他）と操作を全て場合分けし、簡約して条件を分ける。
set_option hygiene false in
macro "crush" : tactic => `(tactic| (
  obtain ⟨enabled, ap, code, other, asks, onces, denies, forwards⟩ := w
  cases enabled <;> cases ap <;> cases code <;> cases other <;>
  rcases e with _ | _ | _ | (_ | _) | _ | _ | _ | _ | _ | _ | _ | _ | _ | _ <;>
  simp_all [step, _root_.other, kill, isLive, isSay, GateInv, apN, maxWrong] <;>
  grind))

theorem inv_init : GateInv init := by simp [GateInv, init, apN]

theorem inv_step (w : W) (e : Ev) (h : GateInv w) : GateInv (step w e).1 := by
  crush

theorem inv_run (w : W) (es : List Ev) (h : GateInv w) : GateInv (run w es) := by
  induction es generalizing w with
  | nil => exact h
  | cons e es ih => exact ih _ (inv_step w e h)

/-- 決まり 7・10・12: 「一度だけ許可」が Hermes へ届くのは、家の画面の許可か、門が有効で番号が有効なときの
「承認＋その番号」だけ。どちらも承認待ちがあり、別の会話の許可済み操作が実行中でないとき。1 回ずつで、承認待ちと番号は残らない。 -/
theorem once_needs_owner_act (w : W) (e : Ev) (h : GateInv w) (hc : (step w e).1.onces ≠ w.onces) :
    (e = .homeOnce ∨ (e = .sayOk ∧ w.enabled = true ∧ ∃ k, w.code = .live k ∧ k < maxWrong))
    ∧ w.ap = true ∧ w.other = false ∧ (step w e).1.onces = w.onces + 1
    ∧ (step w e).1.ap = false ∧ (step w e).1.code = .none := by
  crush

/-- 決まり 8: 拒否が届くのは、家の画面の拒否か、番号が有効なときの「拒否」だけ。 -/
theorem deny_needs_owner_act (w : W) (e : Ev) (h : GateInv w) (hc : (step w e).1.denies ≠ w.denies) :
    (e = .homeDeny ∨ (e = .sayDeny ∧ w.enabled = true ∧ isLive w.code = true))
    ∧ w.ap = true ∧ (step w e).1.denies = w.denies + 1 ∧ (step w e).1.ap = false := by
  crush

/-- 決まり 1: 門が無効なら、Even のどの発言も許可・拒否にならず、承認待ちも番号も変わらない。 -/
theorem disabled_even_cannot (w : W) (e : Ev) (hd : w.enabled = false) (hs : isSay e = true) :
    (step w e).1.onces = w.onces ∧ (step w e).1.denies = w.denies ∧ (step w e).1.ap = w.ap
    ∧ (step w e).1.code = w.code := by
  crush

/-- 決まり 7・9・11: 有効な番号がなければ、Even のどの発言も許可・拒否にならない
（番号が出る前の発言・失効した後の発言・使った後の送り直し）。 -/
theorem no_live_even_cannot (w : W) (e : Ev) (hl : isLive w.code = false) (hs : isSay e = true) :
    (step w e).1.onces = w.onces ∧ (step w e).1.denies = w.denies ∧ (step w e).1.ap = w.ap
    ∧ (step w e).1.code = w.code := by
  crush

/-- 決まり 7: 「承認＋番号」のあと、番号は有効でない（結果が何でも 1 回で使い切る。送り直しは `no_live_even_cannot`）。 -/
theorem say_ok_uses_code (w : W) (h : GateInv w) : isLive (step w .sayOk).1.code = false := by
  have e := Ev.sayOk; crush

/-- 決まり 8: 違う番号は誤りを 1 つ数え、上限に達したら失効する。許可にも拒否にもならない。 -/
theorem wrong_counts_or_locks (w : W) (k : Nat) (h : GateInv w) (hl : w.code = .live k) :
    ((step w .sayWrong).1.code = .live (k + 1) ∧ k + 1 < maxWrong ∨ (step w .sayWrong).1.code = .dead)
    ∧ (step w .sayWrong).1.onces = w.onces ∧ (step w .sayWrong).1.ap = w.ap := by
  have e := Ev.sayWrong; crush

/-- 決まり 11: 失効した番号は、同じ承認待ちの間は有効に戻らない（出し直さない）。 -/
theorem dead_never_revives (w : W) (e : Ev) (h : GateInv w) (hd : w.code = .dead) : isLive (step w e).1.code = false := by
  crush

theorem kill_not_live (c : Code) : isLive (kill c) = false := by cases c <;> rfl

/-- 決まり 11: 期限・再起動・門の入れ直しのあと、有効な番号は残らない。 -/
theorem killers (w : W) (e : Ev) (he : e = .expire ∨ e = .restart ∨ e = .disable ∨ e = .enable) :
    isLive (step w e).1.code = false := by
  rcases he with rfl | rfl | rfl | rfl <;> simp [step, kill_not_live]

/-- 決まり 11: 家の画面で拒否した、または承認待ちが消えたあと、番号は残らない（家の画面の許可のあとは `once_needs_owner_act`）。 -/
theorem home_act_clears (w : W) (e : Ev) (h : GateInv w) (he : e = .homeDeny ∨ e = .gone) :
    (step w e).1.code = .none := by
  rcases he with rfl | rfl <;> (have e := Ev.gone; crush)

/-- 決まり 4: 番号が新しく有効になるのは `ask true` だけで、門が有効で、承認待ちがまだないとき。 -/
theorem code_only_from_ask (w : W) (e : Ev) (hn : isLive w.code = false) (hl : isLive (step w e).1.code = true) :
    e = .ask true ∧ w.enabled = true ∧ w.ap = false ∧ (step w e).1.code = .live 0 := by
  crush

/-- 決まり 9: 門が有効なら、「承認＋番号」「拒否」の形の発言は通常の発言として家へ送られない。
通常の発言が家に受け付けられるのは、承認待ちがないときだけ。 -/
theorem forward_only_plain (w : W) (e : Ev) (hc : (step w e).1.forwards ≠ w.forwards) :
    (e = .sayOther ∨ (w.enabled = false ∧ isSay e = true)) ∧ w.ap = false ∧ isLive w.code = false := by
  crush

/-- 決まり 10: 別の会話の許可済み操作が実行中の間、「一度だけ許可」は届かない。 -/
theorem other_running_blocks (w : W) (e : Ev) (h : GateInv w) (ho : w.other = true) : (step w e).1.onces = w.onces := by
  apply Classical.byContradiction; intro hc; have := once_needs_owner_act w e h hc; simp_all

/-- 全体: 許可と拒否の総数は、起きた承認待ちの数を超えない（総数の不等式のみ）。 -/
theorem acts_le_asks (es : List Ev) : (run init es).onces + (run init es).denies ≤ (run init es).asks := by
  have := inv_run init es inv_init; unfold GateInv at this; omega

/-! ## 操作の並び（実装照合用） -/

def events : List (String × Ev) :=
  [("N", .enable), ("F", .disable), ("Q", .restart), ("A1", .ask true), ("A0", .ask false), ("G", .gone),
   ("K", .sayOk), ("B", .sayWrong), ("D", .sayDeny), ("T", .sayOther), ("H", .homeOnce), ("J", .homeDeny),
   ("E", .expire), ("R", .otherStart), ("U", .otherEnd)]

def resName : Res → String
  | .ok => "ok" | .prompt => "prompt" | .home => "home" | .ignored => "ignored" | .approved => "approved"
  | .operationRunning => "operation_running" | .noPending => "no_pending" | .wrong => "wrong" | .locked => "locked"
  | .denied => "denied" | .reminder => "reminder" | .busy => "busy" | .forwarded => "forwarded"
  | .notPending => "not_pending"

def codeName : Code → String
  | .none => "none" | .live k => s!"live{k}" | .dead => "dead"

def bit (b : Bool) : String := if b then "1" else "0"

/-- 1 行: 並び、各操作の結果、最後の状態（スイッチ・番号・承認待ち・排他・許可数・拒否数・家へ送った発言数）。 -/
def line (name res : String) (w : W) : String :=
  s!"{name} {res} {bit w.enabled} {codeName w.code} {bit w.ap} {bit w.other} {w.onces} {w.denies} {w.forwards}"

partial def walk (depth : Nat) (name res : String) (w : W) : IO Unit := do
  if depth = 0 then return
  for (n, e) in events do
    let (w', r) := step w e
    let name' := if name.isEmpty then n else s!"{name}.{n}"
    let res' := if res.isEmpty then resName r else s!"{res}.{resName r}"
    IO.println (line name' res' w')
    walk (depth - 1) name' res' w'

/-- 長さ 4 までの全ての並び（15 操作）と、「N.A1」（門が有効で番号が出ている）の後ろに長さ 4 までの全ての並び。 -/
def main : IO Unit := do
  walk 4 "" "" init
  let pre := [("N", Ev.enable), ("A1", Ev.ask true)]
  let (w, name, res) := pre.foldl (fun (w, n, r) (s, e) =>
    let (w', x) := step w e
    (w', (if n.isEmpty then s else s!"{n}.{s}"), (if r.isEmpty then resName x else s!"{r}.{resName x}"))) (init, "", "")
  walk 4 name res w
