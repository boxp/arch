/-!
# コハコの家: 添付の上限と結果の小さなモデル (BOXP-677, BOXP-1289)

仕様（チケット BOXP-677 の受入条件と vault Projects/kohako-home/attachment-paste-spec の BOXP-1289 節）から起こした規則。
実装の写しではない。
規則の日本語説明・実装との対応・省いたものは同じディレクトリの README.md にある。Lean 本体だけを使う。

- 証明の検査:   `lean AttachmentModel.lean`
- 境界表の生成: `lean --run AttachmentModel.lean > cases.jsonl`
-/

def MiB : Nat := 1024 * 1024
/-- BOXP-1289: 画面・BFF の 1 件の上限。対応形式すべて 30 MiB。 -/
def fileMax : Nat := 30 * MiB
/-- 中継 (nginx client_max_body_size 31m)。 -/
def proxyMax : Nat := 31 * MiB
/-- BOXP-1289: PDF から本文を読むページ数の上限。 -/
def maxPages : Nat := 2000
/-- BOXP-1289: 文書 1 件で保持する本文の上限（UTF-8 バイト）。 -/
def maxText : Nat := 30 * MiB
/-- 1 メッセージの件数上限。 -/
def maxCount : Nat := 30
/-- 送信時に文書本文を同送する合計の上限（残りは道具で読む）。 -/
def inlineTotal : Nat := 40000
/-- 画面が縮小した画像 1 枚の上限 (180 KiB) と、Hermes へ一度に渡す画像の合計 (5.5 MiB)。 -/
def imageSendMax : Nat := 180 * 1024
def imageTotal : Nat := 11 * MiB / 2

inductive Kind | image | pdf | text | unsupported
  deriving DecidableEq, Repr

inductive PdfOpen | ok | encrypted | unreadable | timeout
  deriving DecidableEq, Repr

/-- 観測できる事実。`pages`/`textBytes`/`hasText` は PDF を開けた場合（テキストは textBytes のみ）。 -/
structure Facts where
  kind : Kind
  size : Nat
  opened : PdfOpen := .ok
  pages : Nat := 1
  textBytes : Nat := 1
  hasText : Bool := true
  deriving Repr

inductive Read | full | part | body0
  deriving DecidableEq, Repr

inductive Outcome
  | proxyTooLarge            -- 中継が断る（画面の検査を迂回したときだけ起きる）
  | tooLarge                 -- 413 too_large
  | unsupported              -- 415 unsupported_type
  | pdfFail (why : PdfOpen)  -- 422 pdf_encrypted / pdf_unreadable / pdf_timeout
  | pdfNoText                -- 422 pdf_no_text
  | accepted (r : Read)
  deriving DecidableEq, Repr

/-- BOXP-1289: どの形式も（形式が分かる前に読む量も）30 MiB。 -/
def limitOf : Kind → Nat
  | _ => fileMax

/-- 規則: 中継 → サイズ → 形式 → 開封 → 本文の有無 → 上限内なら全文、超えれば一部。 -/
def outcome (f : Facts) : Outcome :=
  if f.size > proxyMax then .proxyTooLarge
  else if f.size > limitOf f.kind then .tooLarge
  else match f.kind with
    | .unsupported => .unsupported
    | .image => .accepted .body0
    | .text => if f.textBytes > maxText then .accepted .part else .accepted .full
    | .pdf =>
      if f.opened ≠ .ok then .pdfFail f.opened
      else if !f.hasText then .pdfNoText
      else if f.textBytes > maxText ∨ f.pages > maxPages then .accepted .part
      else .accepted .full

/-- 画面側の事前検査（送る前に止める）。 -/
def clientRejects (f : Facts) : Bool := decide (f.size > limitOf f.kind)

/-! ## 性質 -/

/-- 上限の並び: 1 件の上限 < 中継。画面が許す大きさなら中継は必ず通し、BFF が理由を返せる。 -/
theorem limits_ordered : fileMax < proxyMax := by decide

/-- BOXP-1289: 形式によらず 1 件 30 MiB までは大きさで断らない。 -/
theorem same_limit_for_all (k : Kind) : limitOf k = fileMax := by cases k <;> rfl

/-- 受け付けた添付は必ず種類ごとの上限内。 -/
theorem accepted_within_limit (f : Facts) (r : Read) (h : outcome f = .accepted r) :
    f.size ≤ limitOf f.kind := by
  unfold outcome at h
  by_cases h1 : f.size > proxyMax <;> simp [h1] at h
  by_cases h2 : f.size > limitOf f.kind <;> simp [h2] at h
  omega

/-- 全文読取と言えるのは、本文上限内かつ（PDF なら）ページ上限内のときだけ。 -/
theorem full_means_within (f : Facts) (h : outcome f = .accepted .full) :
    f.textBytes ≤ maxText ∧ (f.kind = .pdf → f.pages ≤ maxPages) ∧ f.kind ≠ .image := by
  unfold outcome at h
  repeat' split at h
  all_goals first | contradiction | (simp_all; omega) | simp_all

/-- 上限を超えたら成功扱い（全文）にならない。 -/
theorem over_limit_not_full (f : Facts) (h : f.kind = .pdf ∧ f.pages > maxPages) :
    outcome f ≠ .accepted .full := by
  intro hf
  have := (full_means_within f hf).2.1 h.1
  omega

/-- 画面の事前検査は BFF のサイズ判定と一致する（画面が通したものを BFF がサイズで断らない）。 -/
theorem client_agrees (f : Facts) :
    clientRejects f = false → outcome f ≠ .tooLarge ∧ outcome f ≠ .proxyTooLarge := by
  intro hc
  have hle : f.size ≤ limitOf f.kind := by
    unfold clientRejects at hc; simp at hc; omega
  have hp : f.size ≤ proxyMax := by
    have : limitOf f.kind ≤ proxyMax := by rw [same_limit_for_all]; decide
    omega
  unfold outcome
  simp [Nat.not_lt.mpr hp, Nat.not_lt.mpr hle]
  split <;> (try split) <;> (try split) <;> (try split) <;> simp

/-! ## 1 回の送信 (BOXP-1289)

送信は件数だけで断る。画像の合計・本文の合計では断らない（受け付ける量と AI が一度に読む量を分ける）。 -/

inductive Send | tooMany | ok
  deriving DecidableEq, Repr

/-- 送信の判定。受け付け済みの添付の大きさ（`sizes`）は判定に使わない。 -/
def sendOutcome (sizes : List Nat) : Send :=
  if sizes.length > maxCount then .tooMany else .ok

/-- 30 件以下なら、どんなに大きな添付の組でも送信を断らない。 -/
theorem send_never_rejects_by_size (sizes : List Nat) (h : sizes.length ≤ maxCount) :
    sendOutcome sizes = .ok := by
  unfold sendOutcome; simp; omega

/-- 31 件以上は件数超過。 -/
theorem send_rejects_count (sizes : List Nat) (h : sizes.length > maxCount) :
    sendOutcome sizes = .tooMany := by
  unfold sendOutcome; simp [h]

/-- 画面が縮小した画像は 30 枚そろっても一度に渡せる合計に収まる。 -/
theorem images_fit : maxCount * imageSendMax ≤ imageTotal := by decide

/-! ### AI に見せる画像 (BOXP-1289 配備後の確認で追加)

稼働中の Hermes (v1.0.0) は 1 回の入力の画像を 10 枚までしか受け付けない（11 枚以上は要求全体を 400 で断る）。
画像は受付順に、見せた枚数が 10 未満で、見せた合計 + 自分が 5.5 MiB 以下の時だけ見せる。見せない画像は
「今回は見ていない」と明示する（送信は断らない）。 -/

/-- Hermes が 1 回の入力で受け付ける画像の枚数。 -/
def imageCountMax : Nat := 10

/-- 受付順の画像の大きさから、見せるか（true）を決める。`c` は見せた枚数、`b` は見せた合計。 -/
def pick : Nat → Nat → List Nat → List Bool
  | _, _, [] => []
  | c, b, x :: xs =>
    if c < imageCountMax ∧ b + x ≤ imageTotal then true :: pick (c + 1) (b + x) xs
    else false :: pick c b xs

def shownCount : List Bool → Nat
  | [] => 0
  | v :: vs => (if v then 1 else 0) + shownCount vs

def shownBytes : List Nat → List Bool → Nat
  | x :: xs, v :: vs => (if v then x else 0) + shownBytes xs vs
  | _, _ => 0

theorem pick_length (c b : Nat) (xs : List Nat) : (pick c b xs).length = xs.length := by
  induction xs generalizing c b with
  | nil => rfl
  | cons x xs ih => simp only [pick]; split <;> simp [ih]

/-- 見せる枚数は Hermes の上限 10 枚以下（11 枚以上を渡して送信全体を失敗させない）。 -/
theorem pick_count_le (c b : Nat) (xs : List Nat) (h : c ≤ imageCountMax) :
    c + shownCount (pick c b xs) ≤ imageCountMax := by
  induction xs generalizing c b with
  | nil => simp [pick, shownCount]; exact h
  | cons x xs ih =>
    simp only [pick]
    split
    · next hc => have := ih (c + 1) (b + x) (by omega); simp only [shownCount]; simp; omega
    · have := ih c b h; simp only [shownCount]; simp; omega

/-- 見せる画像の合計は 5.5 MiB 以下（base64 化しても Hermes の要求上限 10MB に収まる）。 -/
theorem pick_bytes_le (c b : Nat) (xs : List Nat) (h : b ≤ imageTotal) :
    b + shownBytes xs (pick c b xs) ≤ imageTotal := by
  induction xs generalizing c b with
  | nil => simp [shownBytes]; exact h
  | cons x xs ih =>
    simp only [pick]
    split
    · next hc => have := ih (c + 1) (b + x) hc.2; simp only [shownBytes]; simp; omega
    · have := ih c b h; simp only [shownBytes]; simp; omega

theorem ten_resized_fit : imageCountMax * imageSendMax ≤ imageTotal := by decide

/-- 縮小済み（各 180 KiB 以下）なら、受付順の先頭 10 枚をちょうど見せ、残りは見せない。 -/
theorem pick_resized (c b : Nat) (xs : List Nat) (hc : c ≤ imageCountMax) (hb : b ≤ c * imageSendMax)
    (hs : ∀ x ∈ xs, x ≤ imageSendMax) :
    pick c b xs = List.replicate (min xs.length (imageCountMax - c)) true
      ++ List.replicate (xs.length - (imageCountMax - c)) false := by
  induction xs generalizing c b with
  | nil => simp [pick]
  | cons x xs ih =>
    have hx := hs x (by simp)
    have hs' : ∀ y ∈ xs, y ≤ imageSendMax := fun y hy => hs y (by simp [hy])
    simp only [pick]
    by_cases hlt : c < imageCountMax
    · have hfit : b + x ≤ imageTotal := by
        have h1 : (c + 1) * imageSendMax ≤ imageCountMax * imageSendMax := Nat.mul_le_mul_right _ (by omega)
        have h2 := ten_resized_fit
        rw [Nat.succ_mul] at h1; omega
      rw [ite_eq_left ⟨hlt, hfit⟩, ih (c + 1) (b + x) (by omega) (by rw [Nat.succ_mul]; omega) hs']
      have e1 : min (xs.length + 1) (imageCountMax - c) = min xs.length (imageCountMax - (c + 1)) + 1 := by
        simp only [imageCountMax] at *; omega
      have e2 : xs.length + 1 - (imageCountMax - c) = xs.length - (imageCountMax - (c + 1)) := by
        simp only [imageCountMax] at *; omega
      simp only [List.length_cons, e1, e2, List.replicate_succ, List.cons_append]
    · rw [ite_eq_right (fun h => hlt h.1), ih c b hc hb hs']
      have e0 : imageCountMax - c = 0 := by omega
      simp only [List.length_cons, e0, Nat.min_zero, Nat.sub_zero, List.replicate_zero, List.nil_append,
        List.replicate_succ]

/-! ### 本文の同送の配分

文書を本文の短い順に並べ、先頭から「残りの予算 ÷ 残りの件数」と自分の長さの小さい方を配る（均等配分。
短い文書は全文、長い文書は同じ量ずつ）。 -/

def fill : Nat → List Nat → List Nat
  | _, [] => []
  | b, x :: xs => let g := min x (b / (xs.length + 1)); g :: fill (b - g) xs

def total : List Nat → Nat
  | [] => 0
  | x :: xs => x + total xs

theorem fill_length (b : Nat) (xs : List Nat) : (fill b xs).length = xs.length := by
  induction xs generalizing b with
  | nil => rfl
  | cons x xs ih => simp [fill, ih]

/-- 配った合計は予算以下（Hermes の一度に読む量を超えない）。 -/
theorem fill_within_budget (b : Nat) (xs : List Nat) : total (fill b xs) ≤ b := by
  induction xs generalizing b with
  | nil => simp [fill, total]
  | cons x xs ih =>
    simp only [fill, total]
    have h1 := ih (b - min x (b / (xs.length + 1)))
    have h2 : min x (b / (xs.length + 1)) ≤ b :=
      Nat.le_trans (Nat.min_le_right _ _) (Nat.div_le_self _ _)
    omega

/-- 各文書に配る量は自分の本文の長さ以下。 -/
theorem fill_le_each (b : Nat) (xs : List Nat) :
    ∀ i (h : i < xs.length), (fill b xs)[i]'(by rw [fill_length]; exact h) ≤ xs[i] := by
  induction xs generalizing b with
  | nil => intro i h; simp at h
  | cons x xs ih =>
    intro i h
    cases i with
    | zero => simp [fill]; exact Nat.min_le_left _ _
    | succ j => simp [fill]; exact ih _ j (by simp at h; omega)

def Sorted : List Nat → Prop
  | [] => True
  | x :: xs => (∀ y ∈ xs, x ≤ y) ∧ Sorted xs

theorem total_ge_len_mul (x : Nat) (xs : List Nat) (h : ∀ y ∈ xs, x ≤ y) : xs.length * x ≤ total xs := by
  induction xs with
  | nil => simp [total]
  | cons y ys ih =>
    simp only [List.length_cons, total]
    have hy := h y (by simp)
    have := ih (fun z hz => h z (by simp [hz]))
    rw [Nat.succ_mul]; omega

/-- 短い順に並べてあり全部が予算に入るなら、どの文書も全文を同送する（切り詰めない）。 -/
theorem fill_full_when_fits (b : Nat) (xs : List Nat) (hs : Sorted xs) (hb : total xs ≤ b) :
    fill b xs = xs := by
  induction xs generalizing b with
  | nil => rfl
  | cons x xs ih =>
    simp only [fill]
    have hmul := total_ge_len_mul x xs hs.1
    have hx : x ≤ b / (xs.length + 1) := by
      apply (Nat.le_div_iff_mul_le (Nat.succ_pos _)).mpr
      show x * (xs.length + 1) ≤ b
      simp only [total] at hb
      have he : x * (xs.length + 1) = xs.length * x + x := by rw [Nat.mul_succ, Nat.mul_comm]
      omega
    have hg : min x (b / (xs.length + 1)) = x := Nat.min_eq_left hx
    rw [hg, ih (b - x) hs.2 (by simp only [total] at hb; omega)]

/-! ## 境界表（実装照合用）: 各上限の前後と失敗の種類を総当たりで出す -/

def kindName : Kind → String
  | .image => "image" | .pdf => "pdf" | .text => "text" | .unsupported => "unsupported"
def openName : PdfOpen → String
  | .ok => "ok" | .encrypted => "encrypted" | .unreadable => "unreadable" | .timeout => "timeout"
def readName : Read → String
  | .full => "full" | .part => "partial" | .body0 => "none"
def outcomeJson : Outcome → String
  | .proxyTooLarge => "{\"proxy\":413}"
  | .tooLarge => "{\"status\":413,\"error\":\"too_large\"}"
  | .unsupported => "{\"status\":415,\"error\":\"unsupported_type\"}"
  | .pdfFail w => s!"\{\"status\":422,\"error\":\"pdf_{openName w}\"}"
  | .pdfNoText => "{\"status\":422,\"error\":\"pdf_no_text\"}"
  | .accepted r => s!"\{\"status\":201,\"read\":\"{readName r}\"}"

def sizes : List Nat :=
  [1, 5 * MiB, 5 * MiB + 1, fileMax - 1, fileMax, fileMax + 1, proxyMax, proxyMax + 1]

def cases : List Facts := Id.run do
  let mut out : List Facts := []
  for k in [Kind.image, .text, .unsupported] do
    for s in sizes do
      for t in [0, 48001, maxText, maxText + 1] do
        out := out ++ [{ kind := k, size := s, textBytes := t }]
  for s in sizes do
    for o in [PdfOpen.ok, .encrypted, .unreadable, .timeout] do
      for p in [1, maxPages, maxPages + 1] do
        for t in [1, 48001, maxText, maxText + 1] do
          for ht in [true, false] do
            out := out ++ [{ kind := .pdf, size := s, opened := o, pages := p, textBytes := t, hasText := ht }]
  return out

/-- 本文の配分の照合例（短い順に並べ替えた長さ）。実装は受付順の長さを並べ替えてから同じ規則で配る。 -/
def allotCases : List (Nat × List Nat) :=
  [(inlineTotal, []), (inlineTotal, [100]), (inlineTotal, [40000]), (inlineTotal, [40001]),
   (inlineTotal, [24001, 24001]), (inlineTotal, [1600, 1600, 1600]), (inlineTotal, [10, 30000, 30000]),
   (inlineTotal, [0, 5, 39995]), (inlineTotal, [1, 1, 1, 50000000]), (inlineTotal, List.replicate 30 1600),
   (inlineTotal, List.replicate 30 31457280), (inlineTotal, [1000, 2000, 3000, 4000, 100000, 200000]),
   (7, [3, 3, 3]), (0, [5, 5])]

def jsonList (xs : List Nat) : String := "[" ++ ",".intercalate (xs.map toString) ++ "]"

/-- AI に見せる画像の照合例（受付順の大きさ）。 -/
def imageCases : List (List Nat) :=
  [[], List.replicate 10 imageSendMax, List.replicate 11 imageSendMax, List.replicate 30 imageSendMax,
   List.replicate 30 1, [4 * MiB, 4 * MiB], [4 * MiB, 2 * MiB, 1 * MiB], [6 * MiB, 1], [imageTotal], [imageTotal + 1],
   [imageTotal, 1], 6 * MiB :: List.replicate 11 1]

def jsonBools (xs : List Bool) : String := "[" ++ ",".intercalate (xs.map toString) ++ "]"

def main : IO Unit := do
  for xs in imageCases do
    IO.println s!"\{\"case\":\"images\",\"sizes\":{jsonList xs},\"expected\":{jsonBools (pick 0 0 xs)}}"
  for (b, xs) in allotCases do
    IO.println s!"\{\"case\":\"allot\",\"budget\":{b},\"lengths\":{jsonList xs},\"expected\":{jsonList (fill b xs)}}"
  for f in cases do
    IO.println s!"\{\"kind\":\"{kindName f.kind}\",\"size\":{f.size},\"opened\":\"{openName f.opened}\",\"pages\":{f.pages},\"textBytes\":{f.textBytes},\"hasText\":{f.hasText},\"clientRejects\":{clientRejects f},\"expected\":{outcomeJson (outcome f)}}"
