import Maryk.Values.Aggregation

namespace Maryk.DecimalRounding

open Maryk.Aggregation (nearestEven)

def signedQuotient (negative : Bool) (numerator denominator : Nat) : Int :=
  let magnitude : Int := nearestEven numerator denominator
  if negative then -magnitude else magnitude

theorem half_even_at_every_tie (numerator denominator : Nat)
    (tie : 2 * (numerator % denominator) = denominator) :
    nearestEven numerator denominator % 2 = 0 := by
  unfold nearestEven
  by_cases odd : (numerator / denominator) % 2 = 1
  · have notAbove : ¬ denominator < 2 * (numerator % denominator) := by omega
    rw [ite_eq_left (Or.inr ⟨tie, odd⟩)]
    omega
  · have notAbove : ¬ denominator < 2 * (numerator % denominator) := by omega
    simp [notAbove, odd]
    omega

/-- Compare the chosen integer to the rational numerator/denominator in
    numerator units, so the half-unit bound is exact for every magnitude. -/
theorem rounding_error_at_most_half (numerator denominator : Nat) (positive : 0 < denominator) :
    let error := (nearestEven numerator denominator : Int) * denominator - numerator;
    -(denominator : Int) ≤ 2 * error ∧ 2 * error ≤ denominator := by
  have remainder := Nat.mod_lt numerator positive
  have identity := congrArg Int.ofNat (Nat.mod_add_div numerator denominator)
  change (↑(numerator % denominator) : Int) + ↑denominator * ↑(numerator / denominator) = ↑numerator at identity
  dsimp only
  by_cases choosesUpper : denominator < 2 * (numerator % denominator) ∨
      2 * (numerator % denominator) = denominator ∧ (numerator / denominator) % 2 = 1
  · simp only [nearestEven, ite_eq_left choosesUpper, Int.natCast_add, Int.add_mul,
      Int.mul_comm (↑(numerator / denominator)) (↑denominator)]
    rcases choosesUpper with above | tied
    · omega
    · omega
  · have notAbove : ¬ denominator < 2 * (numerator % denominator) := fun above => choosesUpper (Or.inl above)
    simp only [nearestEven, ite_eq_right choosesUpper, Int.mul_comm (↑(numerator / denominator)) (↑denominator)]
    omega

theorem sign_symmetric (numerator denominator : Nat) :
    signedQuotient true numerator denominator = -signedQuotient false numerator denominator := rfl

/-- A negative mean between minus one and minus one half in output units
rounds to minus one even though its truncated integer quotient is zero. -/
theorem negative_subunit_above_half (magnitude count : Nat)
    (subunit : magnitude < count) (aboveHalf : count < 2 * magnitude) :
    signedQuotient true magnitude count = -1 := by
  simp [signedQuotient, nearestEven, Nat.div_eq_of_lt subunit, Nat.mod_eq_of_lt subunit, aboveHalf]

example :
    signedQuotient false 5 2 = 2 ∧ signedQuotient true 7 2 = -4 := by decide

end Maryk.DecimalRounding
