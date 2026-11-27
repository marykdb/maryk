import Maryk.Storage.CurrentQualifierCodec

namespace Maryk.StoredCollectionCount

open Maryk.CurrentQualifierCodec (encodeTail readTail)

def frameDigits : List Nat → List Nat
  | [] => [0]
  | [only] => [only]
  | first :: next :: rest => (128 + first) :: frameDigits (next :: rest)

def readCountPrefix : List Nat → Option (Nat × List Nat)
  | [] => none
  | byte :: more =>
    if byte < 128 then some (byte, more)
    else if byte < 256 then
      (readCountPrefix more).map fun (upper, rest) => (byte - 128 + 128 * upper, rest)
    else none

def encodeCount (count : Nat) : List Nat := frameDigits (encodeTail 5 count)

theorem digits_fit (fuel number : Nat) (digit : Nat)
    (member : digit ∈ encodeTail fuel number) : digit < 128 := by
  induction fuel generalizing number with
  | zero => simp [encodeTail] at member
  | succ fuel ih =>
    by_cases zero : number = 0
    · simp [encodeTail, zero] at member
    · simp only [encodeTail, zero, ite_false, List.mem_cons] at member
      rcases member with h | h
      · subst digit
        exact Nat.mod_lt _ (by decide)
      · exact ih _ h

theorem full_frame_preserves_next_field (digits trailing : List Nat)
    (bounded : ∀ digit ∈ digits, digit < 128) :
    readCountPrefix (frameDigits digits ++ trailing) = some (readTail digits, trailing) := by
  induction digits with
  | nil => rfl
  | cons digit rest ih =>
    have head := bounded digit (by simp)
    have tail := fun item mem => bounded item (List.mem_cons_of_mem digit mem)
    cases rest with
    | nil => simp [frameDigits, readCountPrefix, readTail, head]
    | cons next more =>
      have continued : ¬ 128 + digit < 128 := by omega
      have byte : 128 + digit < 256 := by omega
      simp [frameDigits, readCountPrefix, readTail, continued, byte, ih tail]

theorem encoded_count_roundtrip (count : Nat) (within : count < 2 ^ 31) :
    readCountPrefix (encodeCount count) = some (count, []) := by
  have fits : count < 128 ^ 5 := by omega
  simpa [encodeCount, CurrentQualifierCodec.read_encode_tail 5 count fits] using
    full_frame_preserves_next_field (encodeTail 5 count) [] (fun digit mem => digits_fit 5 count digit mem)

/-- Outer absence is unreadable data. Inner absence is a deletion marker. -/
def checkedCount (bytes : List Nat) : Option (Option Nat) :=
  if bytes = [] ∨ bytes = [0, 0] then some none
  else match readCountPrefix bytes with
  | none => none
  | some (value, trailing) =>
    if trailing = [] ∧ value < 2 ^ 31 ∧ bytes = encodeCount value then some (some value) else none

theorem present_count_requires_canonical_frame (bytes : List Nat) (count : Nat)
    (decoded : checkedCount bytes = some (some count)) :
    bytes = encodeCount count := by
  unfold checkedCount at decoded
  split at decoded
  · simp at decoded
  · cases physical : readCountPrefix bytes with
    | none => simp [physical] at decoded
    | some result =>
      obtain ⟨value, trailing⟩ := result
      rw [physical] at decoded
      change (if trailing = [] ∧ value < 2 ^ 31 ∧ bytes = encodeCount value
        then some (some value) else none) = some (some count) at decoded
      by_cases valid : trailing = [] ∧ value < 2 ^ 31 ∧ bytes = encodeCount value
      · simp only [ite_eq_left valid, Option.some.injEq] at decoded
        exact valid.2.2.trans (congrArg encodeCount decoded)
      · simp [valid] at decoded

example :
    checkedCount [0] = some (some 0) ∧ checkedCount [0, 0] = some none ∧
      readCountPrefix [2, 0] = some (2, [0]) ∧ checkedCount [2, 0] = none := by decide

end Maryk.StoredCollectionCount
