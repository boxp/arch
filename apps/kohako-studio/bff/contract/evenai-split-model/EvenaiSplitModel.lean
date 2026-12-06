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
def mainCases : IO Unit := do
  for line in gen 4 init [] [] do IO.println line
  for line in gen 6 init [] [] do
    let ws := line.splitOn " "
    let n := ((ws.headD "").splitOn ",").length
    if n ≥ 5 && ((ws.getD 1 "").splitOn ",").contains "running" then IO.println line

/-! ## 台帳の模型（BOXP-1074 決まり 7、BOXP-1085 の停滞レビューで追加）

会話の模型は「許可済み」を会話の状態として持つが、実装では家 BFF が追うのをやめる（結果不明）・再起動する・保存に
失敗することがある。ここでは Hermes の実際の状態と、家 BFF の台帳（once 保留・Even 保留・全部保留）を分けて持ち、
門（409 operation_running・Even の 429 busy）が台帳だけを見れば、どの順でも許可済みの操作が 2 つ同時に走らないことを示す。
-/
namespace Ledger

set_option linter.unusedSimpArgs false

/-- Hermes での run の実際の状態（会話ごとに 1 本）。approved は一度だけ許可した操作が走っている。 -/
inductive Real | idle | running | asking | approved
  deriving DecidableEq, Repr

/-- rh/re: Hermes の実際。th/te: 家 BFF の会話がその run を追っている（メモリ）。
oh/oe: 台帳の once 保留。ev: 台帳の Even 保留。all: 台帳の全部保留（壊れた台帳からの起動）。 -/
structure W where
  rh : Real
  re : Real
  th : Bool
  te : Bool
  oh : Bool
  oe : Bool
  ev : Bool
  all : Bool
  deriving DecidableEq, Repr

def init : W := ⟨.idle, .idle, false, false, false, false, false, false⟩

def W.real (w : W) : Conv → Real | .home => w.rh | .even => w.re
def W.tracked (w : W) : Conv → Bool | .home => w.th | .even => w.te
def W.once (w : W) : Conv → Bool | .home => w.oh | .even => w.oe

/-- 会話 c の run を実際の状態 r・追跡 t にする。 -/
def W.put (w : W) : Conv → Real → Bool → W
  | .home, r, t => { w with rh := r, th := t }
  | .even, r, t => { w with re := r, te := t }

def W.setOnce (w : W) : Conv → Bool → W
  | .home, b => { w with oh := b }
  | .even, b => { w with oe := b }

/-- 会話 c の台帳の行を全部消す（終了を確かめた時）。 -/
def W.clear (w : W) : Conv → W
  | .home => { w with oh := false }
  | .even => { w with oe := false, ev := false }

/-- 出来事。submit/approve は書き込みに成功する場合、submitFail/approveFail は台帳に書けない場合。
ask/finish は Hermes の出来事（finish は追っている run が終わり家 BFF が確かめる）。lose は照会の打ち切りで家 BFF が
追うのをやめる（結果不明）。probe は追っていない run が Hermes で終わり、裏の照会（または期限）で消す。
restart は家 BFF の再起動（台帳と保存した会話から戻る）。corrupt は台帳が壊れた状態での起動、expireAll は全部保留の期限。 -/
inductive Ev | submit (c : Conv) | submitFail | ask (c : Conv) | approve (c : Conv) | approveFail (c : Conv)
  | deny (c : Conv) | finish (c : Conv) | lose (c : Conv) | probe (c : Conv) | cancel (c : Conv)
  | restart | corrupt | expireAll
  deriving DecidableEq, Repr

/-- 結果。fail は 503 persist_failed（Hermes へは何も送らない）。 -/
inductive Res | ok | busy | running | stale | fail
  deriving DecidableEq, Repr

/-- 一度だけ許可の門: 自分の会話の状態と台帳だけで決まる（ok なら台帳に書けるかを次に見る）。 -/
def approveGate (otherOnce all tracked : Bool) (r : Real) : Res :=
  if !tracked || r != .asking then .stale else if otherOnce || all then .running else .ok

/-- Even の受付の門: Even の会話の追跡と台帳だけで決まる。 -/
def evenGate (te ev all : Bool) : Res := if te || ev || all then .busy else .ok

def step (w : W) : Ev → W × Res
  | .submit .home => if w.th || w.rh != .idle then (w, .busy) else (w.put .home .running true, .ok)
  | .submit .even => match evenGate w.te w.ev w.all with
    | .ok => ({ w.put .even .running true with ev := true }, .ok)
    | r => (w, r)
  | .submitFail => match evenGate w.te w.ev w.all with
    | .ok => (w, .fail)
    | r => (w, r)
  | .ask c => match w.real c with
    | .running | .approved => ((w.put c .asking (w.tracked c)).setOnce c false, .ok)
    | _ => (w, .ok)
  | .approve c => match approveGate (w.once c.other) w.all (w.tracked c) (w.real c) with
    | .ok => ((w.put c .approved true).setOnce c true, .ok)
    | r => (w, r)
  | .approveFail c => match approveGate (w.once c.other) w.all (w.tracked c) (w.real c) with
    | .ok => (w, .fail)
    | r => (w, r)
  | .deny c => if w.tracked c && w.real c == .asking then (w.put c .running true, .ok) else (w, .stale)
  | .finish c => if w.tracked c then ((w.put c .idle false).clear c, .ok) else (w, .stale)
  | .lose c => if w.tracked c then (w.put c (w.real c) false, .ok) else (w, .stale)
  | .probe c => if !w.tracked c && w.real c != .idle then ((w.put c .idle false).clear c, .ok) else (w, .stale)
  | .cancel c => if w.tracked c then ((w.put c .idle false).clear c, .ok) else (w, .stale)
  | .restart => (w, .ok)
  | .corrupt => ({ w with oh := false, oe := false, ev := false, all := true }, .ok)
  | .expireAll =>
    -- 前提: 全部保留の期限（24 時間）までに、それより前の run は Hermes で終わっている。
    if w.all && w.rh != .approved && w.re != .approved && w.re == .idle then ({ w with all := false }, .ok)
    else (w, .stale)

def run (w : W) : List Ev → W
  | [] => w
  | e :: es => run (step w e).1 es

/-- 不変条件: Hermes で許可済みの操作・Even の run があれば、台帳に行がある（または全部保留）。2 つ同時に許可済みはない。 -/
def Inv (w : W) : Prop :=
  (w.rh = .approved → w.oh = true ∨ w.all = true) ∧
  (w.re = .approved → w.oe = true ∨ w.all = true) ∧
  (w.re ≠ .idle → w.ev = true ∨ w.all = true) ∧
  ¬ (w.rh = .approved ∧ w.re = .approved)

theorem inv_init : Inv init := by simp [Inv, init]

theorem inv_step (w : W) (e : Ev) (h : Inv w) : Inv (step w e).1 := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  obtain ⟨h1, h2, h3, h4⟩ := h
  cases e <;> (try cases ‹Conv›) <;>
    simp only [step, W.put, W.setOnce, W.clear, W.real, W.tracked, W.once, approveGate, evenGate, Conv.other] <;>
    (repeat' split) <;> simp_all [Inv] <;>
    (cases rh <;> cases re <;> cases th <;> cases te <;> simp_all) <;>
    (cases oh <;> cases oe <;> cases ev <;> cases all <;> simp_all)
theorem inv_run (es : List Ev) : ∀ w, Inv w → Inv (run w es) := by
  induction es with
  | nil => intro w h; exact h
  | cons e es ih => intro w h; exact ih _ (inv_step w e h)

/-- どの順でも（結果不明・再起動・書き込み失敗・台帳の破損を含めて）、Hermes で許可済みの操作は 2 つ同時に走らない。 -/
theorem never_two_approved (es : List Ev) : ¬ ((run init es).rh = .approved ∧ (run init es).re = .approved) :=
  (inv_run es init inv_init).2.2.2

/-- Even の発言が受け付けられるのは、Hermes に Even の run が無い時だけ（Even の run は 1 つまで）。 -/
theorem even_submit_ok_idle (w : W) (h : Inv w) (ok : (step w (.submit .even)).2 = .ok) : w.re = .idle := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  cases re <;> cases te <;> cases ev <;> cases all <;> simp_all [Inv, step, evenGate, W.put]

/-- 一度だけ許可が通るのは、もう片方の会話の操作が Hermes で許可済みでない時だけ。 -/
theorem approve_ok_other (w : W) (c : Conv) (h : Inv w) (ok : (step w (.approve c)).2 = .ok) :
    w.real c.other ≠ .approved := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  cases c <;> cases rh <;> cases re <;> cases th <;> cases te <;> cases oh <;> cases oe <;> cases all <;>
    simp_all (config := { decide := true }) [Inv, step, approveGate, W.real, W.tracked, W.once, Conv.other, W.put,
      W.setOnce]

/-- 先に書く: 許可・Even の発言が Hermes へ届いた（ok）後は、台帳に行がある。書けない時（fail）は何も変えない。 -/
theorem sent_has_row (w : W) (c : Conv) :
    ((step w (.approve c)).2 = .ok → (step w (.approve c)).1.once c = true) ∧
    ((step w (.submit .even)).2 = .ok → (step w (.submit .even)).1.ev = true) ∧
    (step w (.approveFail c)).1 = w ∧ (step w .submitFail).1 = w := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  cases c <;> cases rh <;> cases re <;> cases th <;> cases te <;> cases oh <;> cases oe <;> cases ev <;> cases all <;>
    simp (config := { decide := true }) [step, approveGate, evenGate, W.real, W.tracked, W.once, Conv.other, W.put,
      W.setOnce]

/-- 台帳の行 (once 保留 2 つ・Even 保留・全部保留)。 -/
def W.rows (w : W) : Bool × Bool × Bool × Bool := (w.oh, w.oe, w.ev, w.all)

/-- 結果不明（追うのをやめる）・再起動・拒否は台帳を減らさない（行は 1 つも消えない）。 -/
theorem keep_rows (w : W) (c : Conv) :
    (step w (.lose c)).1.rows = w.rows ∧ (step w .restart).1.rows = w.rows ∧ (step w (.deny c)).1.rows = w.rows := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  cases c <;> cases th <;> cases te <;> cases rh <;> cases re <;> simp [step, W.rows, W.put, W.real, W.tracked]

/-- 門は台帳と自分の会話だけを見る: もう片方の会話の Hermes の状態・追跡が違っても、許可の結果は同じ。 -/
theorem approve_gate_local (w : W) (c : Conv) :
    (step w (.approve c)).2 = approveGate (w.once c.other) w.all (w.tracked c) (w.real c) := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  cases c <;> simp only [step] <;> split <;> simp_all

theorem even_gate_local (w : W) : (step w (.submit .even)).2 = evenGate w.te w.ev w.all := by
  obtain ⟨rh, re, th, te, oh, oe, ev, all⟩ := w
  simp only [step]; split <;> simp_all

/-! ### 出来事の並びの生成（実装の照合用、`ledger-cases.txt`） -/

def rName : Real → String
  | .idle => "idle" | .running => "running" | .asking => "asking" | .approved => "approved"

def resName : Res → String
  | .ok => "ok" | .busy => "busy" | .running => "running" | .stale => "stale" | .fail => "fail"

def evName : Ev → String
  | .submit c => "S" ++ cName c | .submitFail => "Ze" | .ask c => "Q" ++ cName c | .approve c => "A" ++ cName c
  | .approveFail c => "Y" ++ cName c | .deny c => "D" ++ cName c | .finish c => "F" ++ cName c
  | .lose c => "U" ++ cName c | .probe c => "P" ++ cName c | .cancel c => "C" ++ cName c
  | .restart => "R" | .corrupt => "K" | .expireAll => "E"

/-- 並びに入れる出来事。台帳の破損と全部保留の期限は unit test の例 20 で確かめる（並びには入れない）。
家で追っていない run が残る間の家の新しい発言は模型の外（家の会話は session を切り替えて受け付ける）。 -/
def enabled (w : W) : List Ev :=
  [Conv.home, Conv.even].foldr (fun c acc =>
    let r := w.real c
    let t := w.tracked c
    let sub := if c = .home then (if !t && r != .idle then [] else [Ev.submit c]) else [Ev.submit c, Ev.submitFail]
    let mine := if r = .idle then [] else if t then
        [Ev.approve c, Ev.approveFail c, Ev.deny c, Ev.cancel c, Ev.finish c, Ev.lose c] ++
          (if r = .running || r = .approved then [Ev.ask c] else [])
      else [Ev.probe c] ++ (if r = .running || r = .approved then [Ev.ask c] else [])
    sub ++ mine ++ acc) [Ev.restart]

partial def gen (depth : Nat) (w : W) (pre : List Ev) (res : List Res) : List String :=
  let here := if pre.isEmpty then [] else
    [String.intercalate "," (pre.map evName) ++ " " ++ String.intercalate "," (res.map resName) ++ " " ++
      rName w.rh ++ " " ++ rName w.re]
  if depth = 0 then here
  else here ++ (enabled w).foldr (fun e acc =>
    let (w', r) := step w e
    gen (depth - 1) w' (pre ++ [e]) (res ++ [r]) ++ acc) []

/-- 台帳の行を 0/1 で（家の once 保留・Even の once 保留・Even 保留・全部保留）。 -/
def bits (w : W) : String :=
  String.join ([w.oh, w.oe, w.ev, w.all].map (fun b => if b then "1" else "0"))

/-- 照合用の並び: 無意味な出来事（stale）は入れず、断られる・書けない結果（busy・running・fail）は並びに 1 つまで、再起動は 1 回まで（uniq なら同じ出来事はどれも 1 回まで）。 -/
partial def gen2 (uniq : Bool) (depth : Nat) (w : W) (pre : List Ev) (res : List Res) : List String :=
  let here := if pre.isEmpty then [] else
    [String.intercalate "," (pre.map evName) ++ " " ++ String.intercalate "," (res.map resName) ++ " " ++
      rName w.rh ++ " " ++ rName w.re ++ " " ++ bits w]
  if depth = 0 then here
  else here ++ (enabled w).foldr (fun e acc =>
    let (w', r) := step w e
    let bad := (res ++ [r]).filter (fun x => x != .ok)
    if r == .stale || bad.length > 1 || (if uniq then pre.contains e else e == .restart && pre.contains e) then acc
    else gen2 uniq (depth - 1) w' (pre ++ [e]) (res ++ [r]) ++ acc) []

end Ledger

/-- 引数なしで会話の並び（cases.txt）、`ledger` で台帳の並び（ledger-cases.txt）。 -/
def main (args : List String) : IO Unit := do
  if args == ["ledger"] then
    -- 長さ 5 までで、結果不明・裏の照会・再起動のどれかを含み、最後が門（一度だけ許可か Even の発言）の並び。
    for line in Ledger.gen2 false 5 Ledger.init [] [] do
      let evs := ((line.splitOn " ").headD "").splitOn ","
      let special := evs.any (fun e => e.startsWith "U" || e.startsWith "P" || e == "R")
      let last := evs.getLastD ""
      if special && (last.startsWith "A" || last == "Se") then IO.println line
    -- 長さ 6〜7 で、両方の会話で許可を試し、結果不明・裏の照会・再起動のどれかを含み、最後が許可の並び（同じ出来事は 1 回まで）。
    for line in Ledger.gen2 true 7 Ledger.init [] [] do
      let evs := ((line.splitOn " ").headD "").splitOn ","
      let special := evs.any (fun e => e.startsWith "U" || e.startsWith "P" || e == "R")
      if evs.length ≥ 6 && special && evs.contains "Ah" && evs.contains "Ae" && (evs.getLastD "").startsWith "A" then
        IO.println line
  else mainCases
