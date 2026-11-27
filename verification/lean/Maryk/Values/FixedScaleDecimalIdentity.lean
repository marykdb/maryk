import Std

namespace Maryk.FixedScaleDecimalIdentity

structure Decimal where
  coefficient : Int
  scale : Nat
  deriving DecidableEq

def base (scale : Nat) : Int := (10 : Int) ^ scale

def equalValue (left right : Decimal) : Prop :=
  left.coefficient * base right.scale = right.coefficient * base left.scale

def exactAtScale (decimal : Decimal) (scale : Nat) (coefficient : Int) : Prop :=
  decimal.coefficient * base scale = coefficient * base decimal.scale

private theorem base_nonzero (scale : Nat) : base scale ≠ 0 :=
  Int.pow_ne_zero (by decide)

/-- Canonical storage equality at the model scale is numeric equality,
    including negative values and representations with extra trailing zeros. -/
theorem exact_storage_identity (left right : Decimal) (scale : Nat) (x y : Int)
    (leftExact : exactAtScale left scale x) (rightExact : exactAtScale right scale y) :
    equalValue left right ↔ x = y := by
  unfold exactAtScale at leftExact rightExact
  unfold equalValue
  have leftExpanded : (left.coefficient * base right.scale) * base scale =
      (x * base left.scale) * base right.scale := by
    calc
      _ = (left.coefficient * base scale) * base right.scale := by ac_rfl
      _ = _ := by rw [leftExact]
  have rightExpanded : (right.coefficient * base left.scale) * base scale =
      (y * base left.scale) * base right.scale := by
    calc
      _ = (right.coefficient * base scale) * base left.scale := by ac_rfl
      _ = (y * base right.scale) * base left.scale := by rw [rightExact]
      _ = _ := by ac_rfl
  constructor
  · intro same
    have expanded := congrArg (· * base scale) same
    rw [leftExpanded, rightExpanded] at expanded
    exact Int.eq_of_mul_eq_mul_right (base_nonzero _)
      (Int.eq_of_mul_eq_mul_right (base_nonzero _) expanded)
  · intro same
    apply Int.eq_of_mul_eq_mul_right (base_nonzero scale)
    rw [leftExpanded, rightExpanded, same]

theorem equivalent_operand_needs_no_revision (stored : Decimal) (operand : Decimal) (scale : Nat)
    (coefficient : Int) (storedExact : exactAtScale stored scale coefficient)
    (same : equalValue stored operand) : exactAtScale operand scale coefficient := by
  unfold equalValue at same
  unfold exactAtScale at storedExact ⊢
  apply Int.eq_of_mul_eq_mul_right (base_nonzero stored.scale)
  calc
    _ = (operand.coefficient * base stored.scale) * base scale := by ac_rfl
    _ = (stored.coefficient * base operand.scale) * base scale := by rw [same]
    _ = (stored.coefficient * base scale) * base operand.scale := by ac_rfl
    _ = (coefficient * base stored.scale) * base operand.scale := by rw [storedExact]
    _ = _ := by ac_rfl

example : (⟨-1230, 2⟩ : Decimal) ≠ ⟨-123, 1⟩ ∧ equalValue ⟨-1230, 2⟩ ⟨-123, 1⟩ := by
  unfold equalValue
  constructor <;> decide

end Maryk.FixedScaleDecimalIdentity
