import Maryk.Indexes.ScanBounds

namespace Maryk.IndexFraming

open Maryk.ScanBounds

/-- Complete variable components escape zero and terminate with two zeros.
    Reversed indexes complement each byte after escaping. -/
def frame (mask : UInt8) : List UInt8 → List UInt8
  | [] => [mask, mask]
  | byte :: rest =>
    if byte = 0 then mask :: (255 ^^^ mask) :: frame mask rest
    else (byte ^^^ mask) :: frame mask rest

/-- A differing byte occurs before either component ends. -/
inductive Separated : List UInt8 → List UInt8 → Prop
  | different {a b : UInt8} {as bs : List UInt8} :
      a ≠ b → Separated (a :: as) (b :: bs)
  | same (byte : UInt8) {as bs : List UInt8} :
      Separated as bs → Separated (byte :: as) (byte :: bs)

private theorem masked_injective {a b mask : UInt8} (eq : a ^^^ mask = b ^^^ mask) :
    a = b := by
  have h := congrArg (fun c => c ^^^ mask) eq
  simpa using h

private theorem mask_ne {a mask : UInt8} (nonzero : a ≠ 0) :
    a ^^^ mask ≠ mask := by
  intro eq
  apply nonzero
  apply masked_injective (mask := mask)
  simpa using eq

theorem frames_separated (mask : UInt8) (a b : List UInt8) (different : a ≠ b) :
    Separated (frame mask a) (frame mask b) := by
  induction a generalizing b with
  | nil =>
    cases b with
    | nil => exact False.elim (different rfl)
    | cons y ys =>
      by_cases zero : y = 0
      · simp only [frame, ite_eq_left zero]
        exact .same _ (.different (Ne.symm (mask_ne (by decide))))
      · simp only [frame, ite_eq_right zero]
        exact .different (Ne.symm (mask_ne zero))
  | cons x xs ih =>
    cases b with
    | nil =>
      by_cases zero : x = 0
      · simp only [frame, ite_eq_left zero]
        exact .same _ (.different (mask_ne (by decide)))
      · simp only [frame, ite_eq_right zero]
        exact .different (mask_ne zero)
    | cons y ys =>
      by_cases same : x = y
      · subst y
        have tail := ih ys (fun eq => different (congrArg (List.cons x) eq))
        by_cases zero : x = 0
        · simp only [frame, ite_eq_left zero]
          exact .same _ (.same _ tail)
        · simp only [frame, ite_eq_right zero]
          exact .same _ tail
      · by_cases xzero : x = 0
        · have ynonzero : y ≠ 0 := fun eq => same (xzero.trans eq.symm)
          simp only [frame, ite_eq_left xzero, ite_eq_right ynonzero]
          exact .different (Ne.symm (mask_ne ynonzero))
        · by_cases yzero : y = 0
          · simp only [frame, ite_eq_right xzero, ite_eq_left yzero]
            exact .different (mask_ne xzero)
          · simp only [frame, ite_eq_right xzero, ite_eq_right yzero]
            exact .different (fun eq => same (masked_injective eq))

theorem lex_same_prefix (prefixBytes left right : List UInt8) :
    byteLexLt (prefixBytes ++ left) (prefixBytes ++ right) = byteLexLt left right := by
  induction prefixBytes with
  | nil => rfl
  | cons digit rest ih => simpa [byteLexLt] using ih

/-- Metadata and primary-key bytes cannot affect order across separated components. -/
theorem append_preserves_separated_order {left right : List UInt8}
    (separated : Separated left right) (leftSuffix rightSuffix : List UInt8) :
    byteLexLt (left ++ leftSuffix) (right ++ rightSuffix) = byteLexLt left right := by
  induction separated with
  | different different => simp [byteLexLt, different]
  | same byte _ ih => simpa [byteLexLt] using ih

/-- If the seek step leaves the cursor's framed component intact, it cannot skip
    a row from another component. This also applies to deterministic length metadata. -/
theorem other_component_cursor {left right : List UInt8} (separated : Separated left right)
    (row cursor seek : List UInt8) :
    byteLexLt (left ++ row) (right ++ seek) = byteLexLt (left ++ row) (right ++ cursor) ∧
    byteLexLt (left ++ seek) (right ++ row) = byteLexLt (left ++ cursor) (right ++ row) := by
  constructor <;> rw [append_preserves_separated_order separated, append_preserves_separated_order separated]

/-- Within one framed component, adjacent fixed-width suffix ranks exclude just
    the cursor. The unchanged prefix can include all deterministic metadata. -/
theorem same_component_descending_cursor (body row seek cursor : List UInt8)
    (seekWidth : row.length = seek.length) (cursorWidth : row.length = cursor.length)
    (adjacent : byteRank cursor = byteRank seek + 1) :
    (byteLexLt (body ++ seek) (body ++ row) = false) ↔
      byteLexLt (body ++ row) (body ++ cursor) = true := by
  have seekOrder := fixed_width_byte_order seek row seekWidth.symm
  have cursorOrder := fixed_width_byte_order row cursor cursorWidth
  simp only [lex_same_prefix, ← Bool.not_eq_true, seekOrder, cursorOrder]
  omega

theorem same_component_ascending_cursor (body row seek cursor : List UInt8)
    (seekWidth : row.length = seek.length) (cursorWidth : row.length = cursor.length)
    (adjacent : byteRank seek = byteRank cursor + 1) :
    (byteLexLt (body ++ row) (body ++ seek) = false) ↔
      byteLexLt (body ++ cursor) (body ++ row) = true := by
  have seekOrder := fixed_width_byte_order row seek seekWidth
  have cursorOrder := fixed_width_byte_order cursor row cursorWidth.symm
  simp only [lex_same_prefix, ← Bool.not_eq_true, seekOrder, cursorOrder]
  omega

/-- A union of opposite frame directions can admit a raw predecessor gap.
    Each entry suffix contains its encoded component length and a one-byte key. -/
theorem mixed_frame_predecessor_gap :
    let cursor := frame 255 [] ++ [2, 0]
    let row := frame 0 [255, 255, 1, 255] ++ [6, 1]
    let seek : List UInt8 := [255, 255, 1, 255]
    byteLexLt seek row = true ∧ byteLexLt row cursor = true := by decide

theorem mixed_frame_successor_gap :
    let cursor := frame 255 [] ++ [2, 0]
    let row := frame 0 [255, 255, 2, 0, 0, 1] ++ [10, 1]
    let seek : List UInt8 := [255, 255, 2, 1]
    byteLexLt cursor row = true ∧ byteLexLt row seek = true := by decide

/-- A reverse seek at the original byte key plus an equality check implements
    an exclusive cursor for arbitrary entry lengths. -/
theorem reverse_seek_excluding_cursor (row cursor : List UInt8) :
    byteLexLt row cursor = true ↔ byteLexLt cursor row = false ∧ row ≠ cursor := by
  induction row generalizing cursor with
  | nil => cases cursor <;> simp [byteLexLt]
  | cons x xs ih =>
    cases cursor with
    | nil => simp [byteLexLt]
    | cons y ys =>
      by_cases same : x = y
      · subst y
        simpa [byteLexLt] using ih ys
      · have opposite : y ≠ x := Ne.symm same
        have different : x.toNat ≠ y.toNat := fun eq => same (UInt8.toNat_inj.mp eq)
        have differentLists : x :: xs ≠ y :: ys := fun eq => same (List.cons.inj eq).1
        rw [and_iff_left differentLists]
        simp only [byteLexLt, beq_iff_eq, same, opposite, ite_false]
        change decide (x.toNat < y.toNat) = true ↔ decide (y.toNat < x.toNat) = false
        simp only [decide_eq_true_eq, decide_eq_false_iff_not]
        omega

/-- Appending the minimum byte produces the first key strictly after a cursor. -/
theorem forward_seek_excluding_cursor (row cursor : List UInt8) :
    byteLexLt cursor row = true ↔ byteLexLt row (cursor ++ [0]) = false := by
  induction cursor generalizing row with
  | nil =>
    cases row with
    | nil => decide
    | cons x xs =>
      by_cases zero : x = 0
      · subst x
        cases xs <;> simp [byteLexLt]
      · simp only [List.nil_append, byteLexLt, beq_iff_eq, zero, ite_false, true_iff]
        change decide (x.toNat < 0) = false
        exact decide_eq_false (Nat.not_lt_zero _)
  | cons x xs ih =>
    cases row with
    | nil => simp [byteLexLt]
    | cons y ys =>
      by_cases same : x = y
      · subst y
        simpa [byteLexLt] using ih ys
      · have opposite : y ≠ x := Ne.symm same
        have different : x.toNat ≠ y.toNat := fun eq => same (UInt8.toNat_inj.mp eq)
        simp only [List.cons_append, byteLexLt, beq_iff_eq, same, opposite, ite_false]
        change decide (x.toNat < y.toNat) = true ↔ decide (y.toNat < x.toNat) = false
        simp only [decide_eq_true_eq, decide_eq_false_iff_not]
        omega

end Maryk.IndexFraming
