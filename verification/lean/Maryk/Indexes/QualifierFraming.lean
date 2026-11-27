import Maryk.Indexes.IndexFraming

namespace Maryk.QualifierFraming

open Maryk.ScanBounds Maryk.IndexFraming

def escape (byte : UInt8) : List UInt8 :=
  if byte = 0 then [1, 1] else if byte = 1 then [1, 2] else [byte]

def encode : List UInt8 → List UInt8
  | [] => []
  | byte :: rest => escape byte ++ encode rest

def decode : List UInt8 → Option (List UInt8)
  | [] => some []
  | byte :: rest =>
    if byte = 0 then none
    else if byte = 1 then
      match rest with
      | [] => none
      | second :: tail =>
        if second = 1 then (decode tail).map (List.cons 0)
        else if second = 2 then (decode tail).map (List.cons 1)
        else none
    else (decode rest).map (List.cons byte)

def splitDelimiter : List UInt8 → Option (List UInt8 × List UInt8)
  | [] => none
  | byte :: rest =>
    if byte = 0 then some ([], rest)
    else (splitDelimiter rest).map (fun (before, after) => (byte :: before, after))

def pack (qualifier version : List UInt8) : List UInt8 := encode qualifier ++ (0 :: version)

theorem decode_encode (qualifier : List UInt8) : decode (encode qualifier) = some qualifier := by
  induction qualifier with
  | nil => rfl
  | cons byte rest ih =>
    by_cases zero : byte = 0
    · subst byte
      simp [encode, escape, decode, ih]
    · by_cases one : byte = 1
      · subst byte
        simp [encode, escape, decode, ih]
      · cases encoded : encode rest
        · rw [encoded] at ih
          change some ([] : List UInt8) = some rest at ih
          simp [encode, escape, decode, zero, one, ← Option.some.inj ih]
        · rw [encoded] at ih
          simp [encode, escape, decode, zero, one, encoded, ih]

theorem split_packed_qualifier (qualifier version : List UInt8) :
    splitDelimiter (pack qualifier version) = some (encode qualifier, version) := by
  induction qualifier with
  | nil => rfl
  | cons byte rest ih =>
    change splitDelimiter (encode rest ++ (0 :: version)) = some (encode rest, version) at ih
    by_cases zero : byte = 0
    · subst byte
      simp [pack, encode, escape, splitDelimiter, ih]
    · by_cases one : byte = 1
      · subst byte
        simp [pack, encode, escape, splitDelimiter, ih]
      · simp [pack, encode, escape, splitDelimiter, zero, one, ih]

def unpack (stored : List UInt8) : Option (List UInt8 × List UInt8) := do
  let (encoded, version) ← splitDelimiter stored
  let qualifier ← decode encoded
  pure (qualifier, version)

theorem unpack_pack (qualifier version : List UInt8) :
    unpack (pack qualifier version) = some (qualifier, version) := by
  simp [unpack, split_packed_qualifier, decode_encode]

theorem packed_keys_do_not_collide {first second firstVersion secondVersion : List UInt8}
    (same : pack first firstVersion = pack second secondVersion) :
    first = second ∧ firstVersion = secondVersion := by
  simpa [unpack_pack] using congrArg unpack same

private theorem over_one {byte : UInt8} (zero : byte ≠ 0) (one : byte ≠ 1) : (1 : UInt8) < byte := by
  have h0 : byte.toNat ≠ 0 := fun eq => zero (UInt8.toNat_inj.mp eq)
  have h1 : byte.toNat ≠ 1 := fun eq => one (UInt8.toNat_inj.mp eq)
  change 1 < byte.toNat
  omega

private theorem escape_order {a b : UInt8} (different : a ≠ b) (left right : List UInt8) :
    byteLexLt (escape a ++ left) (escape b ++ right) = decide (a < b) := by
  by_cases az : a = 0 <;> by_cases ao : a = 1 <;>
    by_cases bz : b = 0 <;> by_cases bo : b = 1
  all_goals simp_all [escape, byteLexLt]
  have greater := over_one bz bo
  have positive : (0 : UInt8) < b := by
    change 0 < b.toNat
    have rank : 1 < b.toNat := greater
    omega
  simp [Ne.symm bo, greater, positive]

theorem packed_order_between_distinct_qualifiers {left right : List UInt8}
    (different : left ≠ right) (leftVersion rightVersion : List UInt8) :
    byteLexLt (pack left leftVersion) (pack right rightVersion) = byteLexLt left right := by
  induction left generalizing right with
  | nil =>
    cases right with
    | nil => exact False.elim (different rfl)
    | cons byte rest =>
      by_cases zero : byte = 0
      · subst byte
        simp [pack, encode, escape, byteLexLt]
      · by_cases one : byte = 1
        · subst byte
          simp [pack, encode, escape, byteLexLt]
        · have pos : (0 : UInt8) < byte := by
            change 0 < byte.toNat
            have nz : byte.toNat ≠ 0 := fun eq => zero (UInt8.toNat_inj.mp eq)
            omega
          simp [pack, encode, escape, byteLexLt, zero, one, pos, Ne.symm zero]
  | cons a as ih =>
    cases right with
    | nil =>
      -- The empty qualifier starts with zero, before every escaped digit.
      by_cases zero : a = 0
      · subst a
        simp [pack, encode, escape, byteLexLt]
      · by_cases one : a = 1
        · subst a
          simp [pack, encode, escape, byteLexLt]
        · have notNegative : ¬a < (0 : UInt8) := Nat.not_lt_zero _
          simp [pack, encode, escape, byteLexLt, zero, one, notNegative]
    | cons b bs =>
      by_cases same : a = b
      · subst b
        have tailDifferent : as ≠ bs := fun eq => different (congrArg (List.cons a) eq)
        simpa [pack, encode, List.append_assoc, lex_same_prefix, byteLexLt] using ih tailDifferent
      · simp only [pack, encode, List.append_assoc, escape_order same, byteLexLt, beq_iff_eq, same, ite_false]

theorem packed_order_within_qualifier (qualifier firstRevision secondRevision : List UInt8) :
    byteLexLt (pack qualifier firstRevision) (pack qualifier secondRevision) =
      byteLexLt firstRevision secondRevision := by
  simp [pack, lex_same_prefix, byteLexLt]

def descendingEnd (qualifier : List UInt8) (includeStart : Bool) : List UInt8 :=
  encode qualifier ++ [if includeStart then 1 else 0]

/-- All revisions at the anchor sort below its inclusive fence. Other
    qualifiers are compared by their own order, even across a prefix. -/
theorem desc_inclusive_keeps_entire_qualifier (row anchor version : List UInt8) :
    byteLexLt (pack row version) (descendingEnd anchor true) =
      (byteLexLt row anchor || decide (row = anchor)) := by
  induction row generalizing anchor with
  | nil =>
    cases anchor with
    | nil => simp [pack, descendingEnd, encode, byteLexLt]
    | cons b bs =>
      by_cases zero : b = 0
      · simp [zero, pack, descendingEnd, encode, escape, byteLexLt]
      by_cases one : b = 1
      · simp [one, pack, descendingEnd, encode, escape, byteLexLt]
      have pos : (0 : UInt8) < b := UInt8.lt_trans (by decide) (over_one zero one)
      simp [zero, one, Ne.symm zero, pos, pack, descendingEnd, encode, escape, byteLexLt]
  | cons a rest ih =>
    cases anchor with
    | nil =>
      by_cases zero : a = 0
      · simp [zero, pack, descendingEnd, encode, escape, byteLexLt]
      by_cases one : a = 1
      · simp [one, pack, descendingEnd, encode, escape, byteLexLt]
      have noLess : ¬ a < (1 : UInt8) := by
        have greater := over_one zero one
        change 1 < a.toNat at greater
        change ¬ a.toNat < 1
        omega
      simp [zero, one, noLess, pack, descendingEnd, encode, escape, byteLexLt]
    | cons b bs =>
      by_cases eq : a = b
      · subst b
        simpa [pack, descendingEnd, encode, List.append_assoc, lex_same_prefix, byteLexLt] using ih bs
      · simp [pack, descendingEnd, encode, List.append_assoc, escape_order eq, byteLexLt, eq]

theorem desc_exclusive_skips_entire_qualifier (row anchor version : List UInt8) :
    byteLexLt (pack row version) (descendingEnd anchor false) = byteLexLt row anchor := by
  by_cases same : row = anchor
  · subst row
    have emptyEnd : byteLexLt version [] = false := by cases version <;> rfl
    simp [pack, descendingEnd, lex_same_prefix, byteLexLt, emptyEnd]
    induction anchor <;> simp [byteLexLt, *]
  · exact packed_order_between_distinct_qualifiers same version []

theorem desc_boundary_and_revision_are_independent (row anchor version cutoff : List UInt8)
    (includeStart : Bool) :
    (byteLexLt (pack row version) (descendingEnd anchor includeStart) &&
      !byteLexLt version cutoff) =
    ((byteLexLt row anchor || (includeStart && decide (row = anchor))) &&
      !byteLexLt version cutoff) := by
  cases includeStart with
  | false => simp [desc_exclusive_skips_entire_qualifier]
  | true => simp [desc_inclusive_keeps_entire_qualifier]

-- The marker predates the logical read cutoff, so its reversed version is larger.
example : byteLexLt (pack [24] [9]) (pack [24] [8] ++ [0]) = false := by decide
example : byteLexLt (pack [24] [9]) (descendingEnd [24] true) = true := by decide

/-- A wrapped sum can admit a slice long past the array. -/
example : (1 + 2147483647 : Int32) ≤ 2 := by decide

/-- Subtract only after proving the offset is in bounds. -/
theorem subtraction_slice_check (offset length size : Int)
    (nonnegativeLength : 0 ≤ length) :
    (offset ≤ size ∧ length ≤ size - offset) ↔ offset + length ≤ size := by
  omega

end Maryk.QualifierFraming
