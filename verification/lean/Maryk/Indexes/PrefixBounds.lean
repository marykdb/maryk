import Maryk.Indexes.IndexFraming

namespace Maryk.PrefixBounds

open Maryk.ScanBounds Maryk.IndexFraming

/-- Increment the rightmost nonmaximum byte, clearing the lower digits.
    Kotlin returns the original array on overflow; the model uses none. -/
def nextFixed : List UInt8 → Option (List UInt8)
  | [] => none
  | head :: tail =>
    match nextFixed tail with
    | some next => some (head :: next)
    | none =>
      if head = 255 then none
      else some (UInt8.ofNat (head.toNat + 1) :: List.replicate tail.length 0)

private theorem rank_zeroes (size : Nat) :
    byteRank (List.replicate size 0) = 0 := by
  induction size with
  | zero => rfl
  | succ size ih => simp [List.replicate_succ, byteRank, ih]

private theorem increment_digit {digit : UInt8} (room : digit ≠ 255) :
    (UInt8.ofNat (digit.toNat + 1)).toNat = digit.toNat + 1 := by
  have max := digit.toNat_lt
  have below : digit.toNat ≠ 255 := fun eq => room (UInt8.toNat_inj.mp eq)
  change (digit.toNat + 1) % 256 = digit.toNat + 1
  exact Nat.mod_eq_of_lt (by omega)

theorem next_fixed_correct (prefixBytes : List UInt8) :
    match nextFixed prefixBytes with
    | some next => next.length = prefixBytes.length ∧ byteRank next = byteRank prefixBytes + 1
    | none => byteRank prefixBytes + 1 = 256 ^ prefixBytes.length := by
  induction prefixBytes with
  | nil => rfl
  | cons head tail ih =>
    cases nextTail : nextFixed tail with
    | some next =>
      rw [nextTail] at ih
      change next.length = tail.length ∧ byteRank next = byteRank tail + 1 at ih
      simp [nextFixed, nextTail, ih.1, byteRank, ih.2, Nat.add_assoc]
    | none =>
      rw [nextTail] at ih
      change byteRank tail + 1 = 256 ^ tail.length at ih
      by_cases full : head = 255
      · subst head
        simp only [nextFixed, nextTail, ite_true, byteRank, List.length_cons, Nat.pow_succ]
        change 255 * 256 ^ tail.length + byteRank tail + 1 = 256 ^ tail.length * 256
        rw [Nat.mul_comm (256 ^ tail.length) 256]
        omega
      · simp only [nextFixed, nextTail, ite_eq_right full, List.length_cons,
          List.length_replicate, byteRank, increment_digit full, rank_zeroes, Nat.add_mul, Nat.one_mul]
        refine ⟨True.intro, ?_⟩
        omega

theorem next_fixed_overflows_exactly_at_maximum (prefixBytes : List UInt8) :
    nextFixed prefixBytes = none ↔ byteRank prefixBytes + 1 = 256 ^ prefixBytes.length := by
  have correct := next_fixed_correct prefixBytes
  cases next : nextFixed prefixBytes with
  | none =>
    rw [next] at correct
    simp [correct]
  | some successor =>
    rw [next] at correct
    have fits := byte_rank_fits successor
    rw [correct.1, correct.2] at fits
    simp [Nat.ne_of_lt fits]

theorem equal_width_separated {left right : List UInt8} (width : left.length = right.length)
    (different : left ≠ right) : Separated left right := by
  induction left generalizing right with
  | nil =>
    cases right with
    | nil => exact False.elim (different rfl)
    | cons _ _ => simp at width
  | cons a as ih =>
    cases right with
    | nil => simp at width
    | cons b bs =>
      by_cases same : a = b
      · subst b
        exact .same a (ih (Nat.succ.inj width) (fun eq => different (congrArg (List.cons a) eq)))
      · exact .different same

/-- An inclusive prefix survives the candidate range for every following byte sequence. -/
theorem suffix_within_prefix_bounds (prefixBytes suffixBytes : List UInt8) :
    byteLexLt (prefixBytes ++ suffixBytes) prefixBytes = false ∧
      ∀ ceiling, nextFixed prefixBytes = some ceiling →
        byteLexLt (prefixBytes ++ suffixBytes) ceiling = true := by
  constructor
  · have h := lex_same_prefix prefixBytes suffixBytes []
    simpa [byteLexLt, List.append_nil] using h.trans (show byteLexLt suffixBytes [] = false by
      cases suffixBytes <;> rfl)
  · intro ceiling next
    have correct := next_fixed_correct prefixBytes
    rw [next] at correct
    have distinct : prefixBytes ≠ ceiling := by
      intro eq
      rw [eq] at correct
      omega
    have separated := equal_width_separated correct.1.symm distinct
    have ordered := (fixed_width_byte_order prefixBytes ceiling correct.1.symm).mpr (by omega)
    simpa [List.append_nil] using (append_preserves_separated_order separated suffixBytes []).trans ordered

def inPrefixRange (prefixBytes row : List UInt8) : Bool :=
  !(byteLexLt row prefixBytes) &&
    (nextFixed prefixBytes).elim true (fun ceiling => byteLexLt row ceiling)

/-- Partial string encodings omit the zero terminator. -/
def framePrefix (mask : UInt8) : List UInt8 → List UInt8
  | [] => []
  | byte :: rest =>
    if byte = 0 then mask :: (255 ^^^ mask) :: framePrefix mask rest
    else (byte ^^^ mask) :: framePrefix mask rest

theorem frame_preserves_payload_prefix (mask : UInt8) (prefixBytes suffixBytes : List UInt8) :
    frame mask (prefixBytes ++ suffixBytes) = framePrefix mask prefixBytes ++ frame mask suffixBytes := by
  induction prefixBytes with
  | nil => rfl
  | cons digit rest ih =>
    by_cases zero : digit = 0 <;> simp [frame, framePrefix, zero, ih]

theorem encoded_prefix_entry_survives_seek (mask : UInt8) (prefixBytes suffixBytes metadata : List UInt8) :
    inPrefixRange (framePrefix mask prefixBytes) (frame mask (prefixBytes ++ suffixBytes) ++ metadata) = true := by
  rw [frame_preserves_payload_prefix, List.append_assoc]
  obtain ⟨lower, upper⟩ :=
    suffix_within_prefix_bounds (framePrefix mask prefixBytes) (frame mask suffixBytes ++ metadata)
  simp only [inPrefixRange, lower, Bool.not_false, Bool.true_and]
  cases next : nextFixed (framePrefix mask prefixBytes) with
  | none => rfl
  | some ceiling => exact upper ceiling next

/-- Candidate pruning preserves an independently filtered query in its original order. -/
theorem filter_after_prefix_seek {Row : Type} (rows : List Row) (encode : Row → List UInt8)
    (wanted : Row → Bool) (prefixBytes : List UInt8)
    (coverage : ∀ row, wanted row = true → ∃ suffixBytes, encode row = prefixBytes ++ suffixBytes) :
    (rows.filter (fun row => inPrefixRange prefixBytes (encode row))).filter wanted =
      rows.filter wanted := by
  rw [List.filter_filter]
  apply List.filter_congr
  intro row _
  cases keep : wanted row
  · simp
  · obtain ⟨suffixBytes, encoded⟩ := coverage row keep
    obtain ⟨lower, upper⟩ := suffix_within_prefix_bounds prefixBytes suffixBytes
    rw [encoded]
    have inRange : inPrefixRange prefixBytes (prefixBytes ++ suffixBytes) = true := by
      simp only [inPrefixRange, lower, Bool.not_false, Bool.true_and]
      cases next : nextFixed prefixBytes with
      | none => rfl
      | some ceiling => exact upper ceiling next
    simp [inRange]

/-- Zero padding can admit a shorter nonmatching key, so coverage alone
    cannot justify dropping a residual prefix check on arbitrary keys. -/
example : inPrefixRange [1, 255] [2] = true := by decide

end Maryk.PrefixBounds
