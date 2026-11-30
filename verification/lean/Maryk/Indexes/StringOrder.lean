import Maryk.Indexes.PrefixBounds

namespace Maryk.StringOrder

open Maryk.ScanBounds Maryk.IndexFraming Maryk.PrefixBounds

def unitBytes (unit : UInt16) : List UInt8 :=
  [UInt8.ofNat (unit.toNat / 256), UInt8.ofNat (unit.toNat % 256)]

theorem unit_order_rank (unit : UInt16) : byteRank (unitBytes unit) = unit.toNat := by
  have limit := unit.toNat_lt
  have high : unit.toNat / 256 < 256 := by omega
  have low : unit.toNat % 256 < 256 := by omega
  simp only [unitBytes, byteRank, List.length_cons, List.length_nil, Nat.pow_zero,
    Nat.mul_one, Nat.add_zero]
  change (unit.toNat / 256 % 256) * 256 + (unit.toNat % 256 % 256) = unit.toNat
  rw [Nat.mod_eq_of_lt high, Nat.mod_eq_of_lt low]
  omega

def utf16Bytes : List UInt16 → List UInt8
  | [] => []
  | head :: tail => unitBytes head ++ utf16Bytes tail

def utf16Lt : List UInt16 → List UInt16 → Bool
  | [], [] => false
  | [], _ :: _ => true
  | _ :: _, [] => false
  | a :: as, b :: bs => if a == b then utf16Lt as bs else a < b

theorem utf16_byte_order (a b : List UInt16) :
    byteLexLt (utf16Bytes a) (utf16Bytes b) = utf16Lt a b := by
  induction a generalizing b with
  | nil => cases b <;> rfl
  | cons x xs ih =>
    cases b with
    | nil => rfl
    | cons y ys =>
      by_cases same : x = y
      · subst y
        simpa [utf16Bytes, utf16Lt, lex_same_prefix] using ih ys
      · have different : unitBytes x ≠ unitBytes y := by
          intro equal
          have rank := congrArg byteRank equal
          rw [unit_order_rank, unit_order_rank] at rank
          exact same (UInt16.toNat_inj.mp rank)
        have separate := equal_width_separated (show (unitBytes x).length = (unitBytes y).length by rfl) different
        rw [utf16Bytes, utf16Bytes, append_preserves_separated_order separate]
        simp only [utf16Lt, beq_iff_eq, same, ite_false]
        apply Bool.eq_iff_iff.mpr
        rw [fixed_width_byte_order (unitBytes x) (unitBytes y) (by rfl), unit_order_rank, unit_order_rank]
        change (x.toNat < y.toNat) ↔ decide (x.toNat < y.toNat) = true
        simp

/-- Frame bounds apply to complete components. The trailing metadata may
    differ arbitrarily when the indexed values are distinct. -/
theorem forward_frame_order {a b : List UInt8} (different : a ≠ b) (left right : List UInt8) :
    byteLexLt (frame 0 a ++ left) (frame 0 b ++ right) = byteLexLt a b := by
  induction a generalizing b with
  | nil =>
    cases b with
    | nil => exact False.elim (different rfl)
    | cons d rest =>
      by_cases zero : d = 0
      · subst d
        simp [frame, byteLexLt]
      · have positive : (0 : UInt8) < d := by
          have zn : d.toNat ≠ 0 := fun eq => zero (UInt8.toNat_inj.mp eq)
          change 0 < d.toNat
          omega
        simp [frame, byteLexLt, zero, Ne.symm zero, positive]
  | cons x xs ih =>
    cases b with
    | nil =>
      by_cases zero : x = 0
      · subst x
        simp [frame, byteLexLt]
      · have nonnegative : ¬x < (0 : UInt8) := Nat.not_lt_zero _
        simp [frame, byteLexLt, zero, nonnegative]
    | cons y ys =>
      by_cases same : x = y
      · subst y
        have tail := ih (fun eq => different (congrArg (List.cons x) eq))
        by_cases zero : x = 0
        · subst x
          simpa [frame, byteLexLt] using tail
        · simpa [frame, byteLexLt, zero] using tail
      · by_cases xZero : x = 0 <;> by_cases yZero : y = 0 <;>
          simp_all [frame, byteLexLt]

private theorem inverted_byte_lt (a b : UInt8) :
    decide (a ^^^ 255 < b ^^^ 255) = decide (b < a) := by
  have invert (byte : UInt8) : byte ^^^ 255 = ~~~byte := by
    apply UInt8.toBitVec_inj.mp
    rw [UInt8.toBitVec_xor, UInt8.toBitVec_not]
    change byte.toBitVec ^^^ BitVec.allOnes 8 = ~~~byte.toBitVec
    exact BitVec.xor_allOnes
  simp only [invert, UInt8.lt_iff_toNat_lt, UInt8.toNat_not, UInt8.size]
  have ha := a.toNat_lt
  have hb := b.toNat_lt
  rw [decide_eq_decide]
  omega

private theorem inverted_byte_ne {a b : UInt8} (different : a ≠ b) :
    a ^^^ 255 ≠ b ^^^ 255 := by
  intro same
  have cancel := congrArg (fun x : UInt8 => x ^^^ 255) same
  exact different (by simpa using cancel)

private theorem frame_invert (bytes : List UInt8) :
    frame 255 bytes = (frame 0 bytes).map (fun byte => byte ^^^ 255) := by
  induction bytes with
  | nil => rfl
  | cons byte rest ih =>
    by_cases zero : byte = 0 <;> simp [frame, zero, ih]

private theorem inverted_separated_order {a b : List UInt8} (separate : Separated a b) :
    byteLexLt (a.map (fun byte => byte ^^^ 255)) (b.map (fun byte => byte ^^^ 255)) = byteLexLt b a := by
  induction separate with
  | different different =>
    simp [byteLexLt, Ne.symm different, inverted_byte_ne different, inverted_byte_lt]
  | same _ _ ih => simpa [byteLexLt] using ih

theorem reversed_frame_order {a b : List UInt8} (different : a ≠ b) (left right : List UInt8) :
    byteLexLt (frame 255 a ++ left) (frame 255 b ++ right) = byteLexLt b a := by
  rw [append_preserves_separated_order (frames_separated 255 a b different), frame_invert, frame_invert,
    inverted_separated_order (frames_separated 0 a b different)]
  simpa using forward_frame_order (Ne.symm different) [] []

private theorem utf16_bytes_injective {a b : List UInt16} (same : utf16Bytes a = utf16Bytes b) : a = b := by
  induction a generalizing b with
  | nil => cases b <;> simp_all [utf16Bytes, unitBytes]
  | cons x xs ih =>
    cases b with
    | nil => simp [utf16Bytes, unitBytes] at same
    | cons y ys =>
      simp only [utf16Bytes, unitBytes, List.cons_append, List.nil_append, List.cons.injEq] at same
      obtain ⟨hi, lo, tail⟩ := same
      have units : unitBytes x = unitBytes y := by simp [unitBytes, hi, lo]
      have rank := congrArg byteRank units
      rw [unit_order_rank, unit_order_rank] at rank
      rw [UInt16.toNat_inj.mp rank, ih tail]

theorem string_index_order {a b : List UInt16} (different : a ≠ b) (left right : List UInt8) :
    byteLexLt (frame 0 (utf16Bytes a) ++ left) (frame 0 (utf16Bytes b) ++ right) = utf16Lt a b ∧
    byteLexLt (frame 255 (utf16Bytes a) ++ left) (frame 255 (utf16Bytes b) ++ right) = utf16Lt b a := by
  have encodedDifferent := fun eq => different (utf16_bytes_injective eq)
  constructor
  · rw [forward_frame_order encodedDifferent, utf16_byte_order]
  · rw [reversed_frame_order encodedDifferent, utf16_byte_order]

theorem equal_strings_defer_to_suffix (mask : UInt8) (text : List UInt16) (left right : List UInt8) :
    byteLexLt (frame mask (utf16Bytes text) ++ left) (frame mask (utf16Bytes text) ++ right) =
      byteLexLt left right :=
  lex_same_prefix (frame mask (utf16Bytes text)) left right

-- U+1F600 sorts before U+E000 by UTF-16, and after it by UTF-8.
example : utf16Lt [0xd83d, 0xde00] [0xe000] = true ∧
    byteLexLt [0xee, 0x80, 0x80] [0xf0, 0x9f, 0x98, 0x80] = true := by decide

end Maryk.StringOrder
