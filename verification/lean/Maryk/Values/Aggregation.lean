import Std

namespace Maryk.Aggregation

def narrowSum (lower upper : Int) (values : List Int) : Option Int :=
  let total := values.sum
  if lower ≤ total ∧ total ≤ upper then some total else none

theorem narrow_sum_exact_or_rejected (lower upper : Int) (values : List Int) (result : Int) :
    narrowSum lower upper values = some result ↔ result = values.sum ∧ lower ≤ result ∧ result ≤ upper := by
  dsimp only [narrowSum]
  split <;> simp_all [eq_comm]

theorem integral_sum_independent_of_order (lower upper : Int) {left right : List Int}
    (sameValues : left.Perm right) :
    narrowSum lower upper left = narrowSum lower upper right := by
  have totals : left.sum = right.sum := by
    induction sameValues with
    | nil => rfl
    | cons _ _ ih => simp [ih]
    | swap _ _ _ => simp [Int.add_left_comm]
    | trans _ _ first second => exact first.trans second
  simp [narrowSum, totals]

/-- The sum can exceed the field's range even though dividing its exact
    value gives a representable average. -/
example : narrowSum (-128) 127 [127, 127] = none ∧ ([127, 127] : List Int).sum / 2 = 127 := by
  decide

/-- In units of the smallest representable value, a scaled mantissa may
    need a remainder in the original units to represent its contribution. -/
def represented (scale mantissa remainder : Int) := mantissa * scale + remainder

theorem scaled_add_preserves_remainder (scale mantissa remainder value scaledValue : Int) :
    represented scale (mantissa + scaledValue) (remainder + (value - scaledValue * scale)) =
      represented scale mantissa remainder + value := by
  simp only [represented, Int.add_mul]
  omega

theorem doubling_scale_preserves_remainder (scale mantissa remainder halved : Int) :
    represented (scale * 2) halved (remainder + (mantissa - halved * 2) * scale) =
      represented scale mantissa remainder := by
  simp only [represented, Int.sub_mul, Int.mul_assoc]
  rw [Int.mul_comm (2 : Int) scale]
  omega

/-- Dropping the remainder makes a contribution of one unit disappear on
    a scale of two, before any larger positive and negative terms cancel. -/
example : represented 2 (1 / 2) 0 = 0 ∧ represented 2 (1 / 2) (1 % 2) = 1 := by decide

-- Rounding the average of five inputs in subnormal units can expose even
-- a one-unit scaling error after the large terms cancel.
example : (represented 2 4 (-1) + 2) / 5 = 1 ∧ (represented 2 4 0 + 2) / 5 = 2 := by decide

/-- Ties round toward the even multiple of the output spacing. -/
def nearestEven (numerator denominator : Nat) : Nat :=
  let quotient := numerator / denominator
  let remainder := numerator % denominator
  if 2 * remainder > denominator ∨ (2 * remainder = denominator ∧ quotient % 2 = 1) then
    quotient + 1
  else quotient

/-- Binary64's scaled running total for five maximum values needs a three-unit
    correction. Its spacing is eight units before division and one afterwards. -/
example :
    let max := 2^53 - 1
    let total := 5 * max - 3
    let early := nearestEven (8 * nearestEven (total + 3) 8) 5
    let correction := nearestEven (3 * 2^53) 5
    let separate := nearestEven (nearestEven total 5 * 2^53 + correction) (2^53)
    early = max - 1 ∧ separate = max := by cbv

theorem exact_mean_bounded_before_rounding (lower upper : Int) (values : List Int)
    (inside : ∀ value ∈ values, lower ≤ value ∧ value ≤ upper) :
    lower * (values.length : Int) ≤ values.sum ∧ values.sum ≤ upper * (values.length : Int) := by
  induction values with
  | nil => simp
  | cons head tail ih =>
    have headBounds := inside head (by simp)
    have tailBounds := ih (fun value mem => inside value (List.mem_cons_of_mem _ mem))
    simp only [List.length_cons, Int.natCast_add, Int.cast_ofNat_Int, List.sum_cons, Int.mul_add,
      Int.mul_one]
    omega

end Maryk.Aggregation
