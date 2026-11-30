import Maryk.Values.Aggregation

namespace Maryk.FloatingMean

open Maryk.Aggregation (nearestEven)

private structure Digits where
  quotient : Nat
  remainder : Nat

/-- Append one binary digit of the quotient, keeping the exact remainder. -/
private def nextDigit (count : Nat) (s : Digits) : Digits :=
  if 2 * s.remainder ≥ count then
    ⟨2 * s.quotient + 1, 2 * s.remainder - count⟩
  else ⟨2 * s.quotient, 2 * s.remainder⟩

/-- The loop appends a digit only while the implicit significand bit is
absent. Even at binary64 width, its integer digit and a final rounding carry
are exactly representable. The doubled remainder fits in an unsigned word. -/
theorem digit_and_carry_fit_machine (fractionBits quotient remainder count : Nat)
    (width : fractionBits ≤ 52) (inLoop : quotient < 2^fractionBits)
    (bounded : remainder < count) (fits : count < 2^63) :
    2 * quotient + 1 < 2^53 ∧ 2 * quotient + 2 ≤ 2^53 ∧ 2 * remainder < 2^64 := by
  have limit : 2^fractionBits ≤ 2^52 := Nat.pow_le_pow_right (by decide) width
  omega

private def binaryDigits (count : Nat) : Nat → Digits → Digits
  | 0, s => s
  | n + 1, s => nextDigit count (binaryDigits count n s)

/-- The initial shift aligns at most the leading bits of the two operands.
Thus the unsigned word can hold the result and one subtraction suffices. -/
theorem leading_shift_fits_unsigned_word (magnitude count shift : Nat)
    (larger : magnitude ≤ count) (positive : 0 < count) (fits : count < 2^63)
    (aligned : shift ≤ count.log2 - magnitude.log2) :
    magnitude * 2^shift < 2 * count ∧ magnitude * 2^shift < 2^64 := by
  have ordered : magnitude.log2 ≤ count.log2 := by
    by_cases zero : magnitude = 0
    · simp [zero]
    · exact (Nat.le_log2 (by omega)).mpr (Nat.le_trans (Nat.log2_self_le zero) larger)
  have bound : magnitude * 2^shift < 2 * count := calc
    _ < 2^(magnitude.log2 + 1) * 2^shift := Nat.mul_lt_mul_of_pos_right Nat.lt_log2_self (Nat.two_pow_pos _)
    _ = 2^(magnitude.log2 + 1 + shift) := (Nat.pow_add ..).symm
    _ ≤ 2^(count.log2 + 1) := Nat.pow_le_pow_right (by decide) (by omega)
    _ = 2 * 2^count.log2 := by rw [Nat.pow_succ, Nat.mul_comm]
    _ ≤ 2 * count := Nat.mul_le_mul_left _ (Nat.log2_self_le (by omega))
  exact ⟨bound, by omega⟩

theorem initial_digit_needs_at_most_one_subtraction (scaled count : Nat) (below : scaled < 2 * count) :
    (if scaled ≥ count then (1, scaled - count) else (0, scaled)) = (scaled / count, scaled % count) := by
  split
  · rename_i ge
    have quotient : scaled / count = 1 := Nat.div_eq_of_lt_le (by omega) (by omega)
    have remainder := Nat.mod_add_div scaled count
    rw [quotient] at remainder ⊢
    simp only [Nat.mul_one] at remainder
    congr 1; omega
  · rename_i lt
    simp [Nat.div_eq_of_lt (Nat.lt_of_not_ge lt), Nat.mod_eq_of_lt (Nat.lt_of_not_ge lt)]

private theorem binary_digits_exact (count n : Nat) (s : Digits) (bounded : s.remainder < count) :
    let result := binaryDigits count n s
    result.remainder < count ∧
      result.quotient * count + result.remainder = (s.quotient * count + s.remainder) * 2^n := by
  induction n with
  | zero => simpa [binaryDigits] using bounded
  | succ n ih =>
    obtain ⟨bound, represented⟩ := ih
    dsimp only at bound represented ⊢
    rw [Nat.pow_succ, ← Nat.mul_assoc, ← represented, Nat.mul_comm (_ + _) 2]
    simp only [binaryDigits, nextDigit]
    split
    · simp only [Nat.add_mul, Nat.one_mul, Nat.mul_add, Nat.mul_assoc]
      constructor <;> omega
    · rename_i below
      exact ⟨Nat.lt_of_not_ge below, by simp [Nat.mul_add, Nat.mul_assoc]⟩

/-- At either the normal significand width or the subnormal exponent limit,
the integer loop rounds the exact scaled magnitude once. This applies after
any number of digits, including a leading shift with zero quotient. -/
theorem binary_quotient_rounds_once (magnitude count steps : Nat) (positive : 0 < count) :
    let digits := binaryDigits count steps ⟨magnitude / count, magnitude % count⟩
    (if 2 * digits.remainder > count ∨
      2 * digits.remainder = count ∧ digits.quotient % 2 = 1
     then digits.quotient + 1 else digits.quotient) = nearestEven (magnitude * 2^steps) count := by
  let s : Digits := ⟨magnitude / count, magnitude % count⟩
  obtain ⟨bound, represented⟩ := binary_digits_exact count steps s (Nat.mod_lt _ positive)
  have initial : s.quotient * count + s.remainder = magnitude := by
    simpa [s, Nat.mul_comm, Nat.add_comm] using Nat.mod_add_div magnitude count
  rw [initial] at represented
  dsimp only
  unfold nearestEven
  rw [← represented]
  simp [Nat.add_comm (_ * count), Nat.add_mul_div_right _ _ positive, Nat.div_eq_of_lt bound,
    Nat.mod_eq_of_lt bound, s]

end Maryk.FloatingMean
