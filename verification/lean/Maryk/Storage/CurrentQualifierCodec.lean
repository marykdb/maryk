import Maryk.Storage.SchemaReservations

namespace Maryk.CurrentQualifierCodec

def encodeTail : Nat → Nat → List Nat
  | 0, _ => []
  | fuel + 1, index =>
    if index = 0 then [] else index % 128 :: encodeTail fuel (index / 128)

def readTail : List Nat → Nat
  | [] => 0
  | digit :: rest => digit + 128 * readTail rest

theorem read_encode_tail (fuel index : Nat) (fits : index < 128 ^ fuel) :
    readTail (encodeTail fuel index) = index := by
  induction fuel generalizing index with
  | zero =>
    simp at fits
    have zero : index = 0 := by omega
    simp [encodeTail, readTail, zero]
  | succ fuel ih =>
    by_cases zero : index = 0
    · simp [encodeTail, readTail, zero]
    · have next : index / 128 < 128 ^ fuel := by
        rw [Nat.div_lt_iff_lt_mul (by decide)]
        simpa [Nat.pow_succ] using fits
      simp [encodeTail, readTail, zero, ih _ next]
      omega

-- The continuation bits delimit these digits. A terminal zero is overlong.
def validTail : List Nat → Prop
  | [] => True
  | [digit] => 0 < digit ∧ digit < 128
  | digit :: next :: rest => digit < 128 ∧ validTail (next :: rest)

theorem canonical_tail_from_terminal_digit (digits : List Nat) (fuel : Nat)
    (valid : validTail digits) (fits : digits.length ≤ fuel) :
    encodeTail fuel (readTail digits) = digits := by
  induction digits generalizing fuel with
  | nil => cases fuel <;> simp [encodeTail, readTail]
  | cons digit rest ih =>
    cases fuel with
    | zero => simp at fits
    | succ fuel =>
      have tailFits : rest.length ≤ fuel := by simpa using fits
      have digitFits : digit < 128 := by cases rest <;> simp_all [validTail]
      have tailValid : validTail rest := by cases rest <;> simp_all [validTail]
      have nonzero : digit + 128 * readTail rest ≠ 0 := by
        cases rest with
        | nil => simp [readTail, validTail] at valid ⊢; omega
        | cons next rest =>
          have nonempty := ih fuel tailValid tailFits
          intro zero
          have tailZero : readTail (next :: rest) = 0 := by omega
          rw [tailZero] at nonempty
          cases fuel <;> simp [encodeTail] at nonempty
      have mod : (digit + 128 * readTail rest) % 128 = digit := by omega
      have div : (digit + 128 * readTail rest) / 128 = readTail rest := by omega
      simp only [encodeTail, readTail, nonzero, ite_false, mod, div, ih fuel tailValid tailFits]

structure Encoded where
  first : Nat
  tail : List Nat
  deriving DecidableEq

def encode (index kind : Nat) : Encoded :=
  ⟨8 * (index % 16) + kind, encodeTail 4 (index / 16)⟩

def readIndex (bytes : Encoded) : Nat :=
  bytes.first / 8 + 16 * readTail bytes.tail

def readKind (bytes : Encoded) : Nat := bytes.first % 8

theorem qualifier_round_trip (index kind : Nat)
    (indexFits : index < 2 ^ 32) (kindFits : kind < 8) :
    (readIndex (encode index kind), readKind (encode index kind)) = (index, kind) := by
  have tailFits : index / 16 < 128 ^ 4 := by
    rw [Nat.div_lt_iff_lt_mul (by decide)]
    exact indexFits
  apply Prod.ext <;> simp only [readIndex, readKind, encode, read_encode_tail 4 _ tailFits] <;> omega

theorem accepted_frame_is_unique (bytes : Encoded)
    (firstFits : bytes.first < 128) (valid : validTail bytes.tail) (tailFits : bytes.tail.length ≤ 4) :
    encode (readIndex bytes) (readKind bytes) = bytes := by
  obtain ⟨first, tail⟩ := bytes
  simp only [encode, readIndex, readKind] at *
  have hmod : (first / 8 + 16 * readTail tail) % 16 = first / 8 := by omega
  have hdiv : (first / 8 + 16 * readTail tail) / 16 = readTail tail := by omega
  rw [hmod, hdiv, canonical_tail_from_terminal_digit _ _ valid tailFits]
  congr
  omega

theorem zero_padding_cannot_change_the_decoded_index (tail : List Nat) :
    readTail (tail ++ [0]) = readTail tail := by
  induction tail with
  | nil => rfl
  | cons digit rest ih => simp [readTail, ih]

theorem padding_changes_width_but_not_identity (index kind : Nat) :
    let canonical := encode index kind
    let padded : Encoded := ⟨canonical.first, canonical.tail ++ [0]⟩
    readIndex padded = readIndex canonical ∧ padded.tail.length > canonical.tail.length := by
  simp [readIndex, zero_padding_cannot_change_the_decoded_index]

example : ¬ validTail [0] := by simp [validTail]

open SchemaReservations

theorem canonical_field_survives_compatible_publication
    (source target : Schema Nat) (step : Compatible source target)
    (index kind value : Nat) (indexFits : index < 2 ^ 32) (kindFits : kind < 8)
    (known : source.active index = true) :
    decodeField target (readIndex (encode index kind)) value =
      .ok (if target.active index then some value else none) := by
  have identity := congrArg Prod.fst (qualifier_round_trip index kind indexFits kindFits)
  simp only at identity
  rw [identity]
  cases active : target.active index with
  | false => simp [decodeField, step.retire index known active]
  | true =>
    have unreserved : target.reserved index = false := by
      cases h : target.reserved index with
      | false => rfl
      | true =>
        have inactive := step.disjoint index h
        simp [active] at inactive
    simp [decodeField, active, unreserved]

theorem canonical_fresh_field_uses_its_default_without_storing_it
    (target : Schema Nat) (row : Nat → Option Nat) (index kind : Nat)
    (defaultValue : Option Nat) (indexFits : index < 2 ^ 32) (kindFits : kind < 8)
    (active : target.active index = true) (absent : row index = none) :
    let decoded := readIndex (encode index kind)
    storedValue target row decoded = none ∧ typedValue target row decoded defaultValue = defaultValue := by
  have identity := congrArg Prod.fst (qualifier_round_trip index kind indexFits kindFits)
  simp only at identity
  simpa only [identity] using new_field_default_leaves_raw_value_absent target row index defaultValue active absent

end Maryk.CurrentQualifierCodec
