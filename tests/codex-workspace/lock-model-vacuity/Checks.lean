/-! # 空虚性・到達性・期待結果の検査（BOXP-1003。モデルの末尾に連結して使う。必須 CI ではない）

このファイルは単独では読めない。`run.sh` が `LockModel.lean`（またはその変異版）の後ろに連結する。
出力は `VAC:` で始まる行（自動検査の判定）と、Lean のエラー（具体例・期待結果の不一致）。 -/

open Lean Meta Elab Command

/-- 局所変数のうち型が `R` か `Option _` のものを全て場合分けする（自動証明の補助）。 -/
partial def splitAll (g : MVarId) : MetaM (List MVarId) := g.withContext do
  for d in (← getLCtx) do
    if d.isImplementationDetail then continue
    let t ← whnf d.type
    if t.isConstOf ``R then
      let gs ← g.cases d.fvarId
      return (← gs.toList.mapM fun s => splitAll s.mvarId).flatten
  return [g]

/-- `ty`（定理の型）の前提だけを残し、結論を `False` にした命題を作る。
`withGood` のときは、型が `St` の最初の変数 `s` について `Good s` も前提に足す。 -/
def falseGoal (ty : Expr) (withGood : Bool) : MetaM Expr :=
  forallTelescope ty fun xs _ => do
    let mut extra : Option Expr := none
    if withGood then
      for x in xs do
        if (← whnf (← inferType x)).isConstOf ``St then
          extra := some (mkApp (mkConst ``Good) x); break
    match extra with
    | some g => mkForallFVars xs (← mkArrow g (mkConst ``False))
    | none => if withGood then throwError "no state variable" else mkForallFVars xs (mkConst ``False)

/-- 自動証明を 1 回試す。閉じれば true。失敗・時間切れは false（= 未発見。満たせる証拠ではない）。 -/
def tryClose (goal : Expr) (raw : Bool := false) : TermElabM Bool := do
  let mv ← mkFreshExprMVar goal
  -- raw: ATP Checkers の VacuousCheck と同じ形（定義を展開・場合分けせず omega → grind）
  if raw then
    try
      let ok ← withTheReader Core.Context (fun c => { c with maxHeartbeats := 400000 * 1000 }) (do
        let (_, g) ← mv.mvarId!.intros
        let tac ← `(tactic| first | omega | grind)
        let rest ← Tactic.run g (Tactic.evalTactic tac)
        pure rest.isEmpty)
      return ok
    catch _ => return false
  let tac ← `(tactic| (intros; simp only [ownOf, other, OwnOk, Good, accepting, stale, mine, markerExpired] at *; grind))
  try
    withTheReader Core.Context (fun c => { c with maxHeartbeats := 400000 * 1000 }) do
      let (_, g) <- mv.mvarId!.intros
      for sg in (<- splitAll g) do
        let rest <- Tactic.run sg (Tactic.evalTactic tac)
        unless rest.isEmpty do return false
      return true
  catch _ => return false

/-- `#vacuity thm`: 前提から False が出るか（前提矛盾）と、不変条件 Good を足すと False が出るか（到達不能の疑い）。 -/
elab "#vacuity " id:ident : command => liftTermElabM do
  let n ← realizeGlobalConstNoOverload id
  let ty := (← getConstInfo n).type
  let v0 ← tryClose (← falseGoal ty false) (raw := true)
  let v1 ← tryClose (← falseGoal ty false)
  let v2 ← try tryClose (← falseGoal ty true) catch _ => pure false
  let r1 := if v1 then "CONTRADICTORY" else "not-found"
  let r2 := if v2 then "UNREACHABLE-UNDER-Good" else "not-found"
  let r0 := if v0 then "CONTRADICTORY" else "not-found"
  logInfo m!"VAC:{n}:premise-false={r1}:with-Good={r2}:raw={r0}"

#vacuity fresh_unmarked_lock_survives
#vacuity beat_changes_only_own_run
#vacuity release_removes_only_own_run
#vacuity stopping_owner_cannot_acquire
#vacuity own_lock_not_reclaimed_by_self
#vacuity marked_lock_recovered
#vacuity restart_resumes
#vacuity expired_marker_retired

/-! ## 具体例への適用（人が選んだ到達可能な状態で、各定理の前提が実際に満たせるか）

状態は初期状態から操作列で作るので到達可能。前提は `decide` で確かめる。定理の前提が変わって
満たせなくなると、ここが型エラーになる。 -/

def runRev : List Ev → St
  | [] => {}
  | e :: es => step (runRev es) e

/-- 操作列（先頭から順に）を初期状態から適用した状態。 -/
def runOps (es : List Ev) : St := runRev es.reverse

theorem reach_runRev : ∀ es, Reachable (runRev es)
  | [] => .init
  | e :: es => .step _ e (reach_runRev es)

theorem good_run (es : List Ev) : Good (runOps es) := good_reachable _ (reach_runRev _)

-- 規則 1: A が取った直後の lock を、B の取得・回収・再起動から守る
example := fresh_unmarked_lock_survives (runOps [.acquire .A]) .B ⟨.A, 0, 0, 0⟩ (by decide) (by decide) (by decide)
-- 規則 2: B の heartbeat は A の lock を変えない
example := beat_changes_only_own_run (runOps [.acquire .A]) .B ⟨.A, 0, 0, 0⟩ (by decide) (by decide)
-- 規則 3: B の解放は A の lock を消さない
example := release_removes_only_own_run (runOps [.acquire .A, .acquire .B, .release .B]) .B ⟨.A, 0, 0, 0⟩ (by decide) (by decide)
-- 規則 4: 計画停止を始めた A は取れない
example := stopping_owner_cannot_acquire (runOps [.shutdown .A]) .A (by decide)
-- 規則 5: 期限切れでも A 自身の取得・回収では奪わない
example := own_lock_not_reclaimed_by_self (runOps [.acquire .A, .tick 3601]) .A ⟨.A, 0, 0, 0⟩ (by decide) (by decide)
-- 規則 6: A が取って計画停止した lock は期限前に回収される
example := marked_lock_recovered (runOps [.acquire .A, .shutdown .A]) ⟨.A, 0, 0, 0⟩ (by decide) (by decide) (by decide)
-- 規則 8: 計画停止した A も再起動すれば取れる
example := restart_resumes (runOps [.acquire .A, .shutdown .A]) .A (good_run _)
-- 規則 9: lock のない古い印は B の回収で片付く
example := expired_marker_retired (runOps [.shutdown .A, .tick 3601]) .A 0 (by decide) (by decide) (by decide)
  (by intro l h; simp [runOps, runRev, step, ownOf, setOwn] at h)

/-! ## 人が仕様から書いた期待結果（モデルから生成しない）との照合 -/

def parseEv : String → Option Ev
  | "aA" => some (.acquire .A) | "aB" => some (.acquire .B)
  | "bA" => some (.beat .A) | "bB" => some (.beat .B)
  | "rA" => some (.release .A) | "rB" => some (.release .B)
  | "cA" => some (.recover .A) | "cB" => some (.recover .B)
  | "sA" => some (.shutdown .A) | "sB" => some (.shutdown .B)
  | "RA" => some (.restart .A) | "RB" => some (.restart .B)
  | "t90" => some (.tick 90) | "t91" => some (.tick 91) | "t3601" => some (.tick 3601)
  | _ => none

def oracleLine (ops : String) : String :=
  line ((ops.splitOn ",").filterMap parseEv).reverse
