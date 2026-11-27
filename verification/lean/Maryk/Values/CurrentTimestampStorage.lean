import Std

namespace Maryk.CurrentTimestampStorage

/-- Storage keeps signed epoch seconds in a biased seven-byte word and
    appends a nonnegative fraction in the declared precision. -/
def secondsBias : Int := 2^55

def secondWord (seconds : Int) : Int := seconds + secondsBias

theorem seconds_fit_seven_bytes (seconds : Int)
    (minimum : -secondsBias ≤ seconds) (maximum : seconds < secondsBias) :
    0 ≤ secondWord seconds ∧ secondWord seconds < 2^56 := by
  simp only [secondWord, secondsBias] at *
  omega

theorem seconds_word_roundtrip (seconds : Int) :
    secondWord seconds - secondsBias = seconds := by
  simp [secondWord]

def splitTimestamp (unitsPerSecond instant : Int) : Int × Int :=
  (instant / unitsPerSecond, instant % unitsPerSecond)

def joinTimestamp (unitsPerSecond : Int) (parts : Int × Int) : Int :=
  parts.1 * unitsPerSecond + parts.2

theorem split_is_canonical (unitsPerSecond instant : Int) (positive : 0 < unitsPerSecond) :
    0 ≤ (splitTimestamp unitsPerSecond instant).2 ∧
      (splitTimestamp unitsPerSecond instant).2 < unitsPerSecond := by
  exact ⟨Int.emod_nonneg _ (by omega), Int.emod_lt_of_pos _ positive⟩

theorem split_timestamp_roundtrip (unitsPerSecond instant : Int) :
    joinTimestamp unitsPerSecond (splitTimestamp unitsPerSecond instant) = instant := by
  simpa [joinTimestamp, splitTimestamp, Int.mul_comm, Int.add_comm]
    using Int.ediv_mul_add_emod instant unitsPerSecond

/-- Lexicographic comparison of the encoded fields is chronological.
    A whole second outranks every within-second fraction. -/
theorem chronological_order (units : Int) (positive : 0 < units)
    (as af bs bf : Int) (afRange : 0 ≤ af ∧ af < units) (bfRange : 0 ≤ bf ∧ bf < units) :
    (secondWord as < secondWord bs ∨ (secondWord as = secondWord bs ∧ af < bf)) ↔
      joinTimestamp units (as, af) < joinTimestamp units (bs, bf) := by
  have before (first second firstFraction secondFraction : Int)
      (ordered : first < second) (firstUpper : firstFraction < units)
      (secondLower : 0 ≤ secondFraction) :
      first * units + firstFraction < second * units + secondFraction := by
    have step := Int.mul_le_mul_of_nonneg_right (show first + 1 ≤ second by omega) (Int.le_of_lt positive)
    rw [Int.add_mul, Int.one_mul] at step
    omega
  simp only [secondWord, joinTimestamp]
  rcases Int.lt_trichotomy as bs with h | h | h
  · constructor
    · intro _
      exact before as bs af bf h afRange.2 bfRange.1
    · intro _
      exact Or.inl (by omega)
  · subst bs
    omega
  · have reverse := before bs as bf af h bfRange.2 afRange.1
    omega

/-- Reject a conversion that normalizes or saturates out-of-range fields. -/
def acceptDecoded (requested decoded : Int × Int) : Option (Int × Int) :=
  if requested = decoded then some decoded else none

theorem accepted_fields_preserve_instant (units : Int) (requested decoded result : Int × Int)
    (accepted : acceptDecoded requested decoded = some result) :
    joinTimestamp units result = joinTimestamp units requested := by
  unfold acceptDecoded at accepted
  split at accepted <;> simp_all

example :
    splitTimestamp 1000 (-1) = (-1, 999) ∧ splitTimestamp 1_000_000_000 (-1) = (-1, 999_999_999) := by
  decide

/-- An ordinary update advances the revision only when its persisted value
    changes. A replicated watermark is handled by a separate caller. -/
structure StoredScalar where
  value : Int
  revision : Nat
  deriving DecidableEq

def quantize (width value : Int) : Int := value / width * width

def applyQuantized (width : Int) (state : StoredScalar) (operand : Int) (revision : Nat) :
    StoredScalar :=
  let next := quantize width operand
  if state.value = next then state else ⟨next, revision⟩

theorem same_quantized_value_preserves_revision (width : Int) (state : StoredScalar) (operand : Int)
    (revision : Nat) (same : quantize width operand = state.value) :
    applyQuantized width state operand revision = state := by
  simp [applyQuantized, same]

theorem different_quantized_value_advances_revision (width : Int) (state : StoredScalar) (operand : Int)
    (revision : Nat) (different : quantize width operand ≠ state.value) :
    applyQuantized width state operand revision = ⟨quantize width operand, revision⟩ := by
  simp [applyQuantized, Ne.symm different]

-- Both nanosecond inputs lie in the same millisecond before the epoch.
example :
    let input := -1999889
    let equivalent := -1000001
    let stored := quantize 1000000 input
    input ≠ equivalent ∧ stored ≠ equivalent ∧
      applyQuantized 1000000 ⟨stored, 10⟩ equivalent 11 = ⟨stored, 10⟩ := by decide

end Maryk.CurrentTimestampStorage
