import Std

namespace Maryk.TimeOfDayStorage

inductive Precision
  | seconds | millis | nanos
  deriving DecidableEq

def Precision.unitsPerDay : Precision → Nat
  | .seconds => 86_400
  | .millis => 86_400_000
  | .nanos => 86_400_000_000_000

def Precision.nanosPerUnit : Precision → Nat
  | .seconds => 1_000_000_000
  | .millis => 1_000_000
  | .nanos => 1

def Precision.width : Precision → Nat
  | .seconds => 3
  | .millis => 4
  | .nanos => 6

theorem last_unit_fits_storage_width (precision : Precision) :
    precision.unitsPerDay < 256 ^ precision.width := by
  cases precision <;> decide

def decode (precision : Precision) (word : Nat) : Option Nat :=
  if word < precision.unitsPerDay then some (word * precision.nanosPerUnit) else none

theorem decoded_is_within_one_day (precision : Precision) (word nanos : Nat)
    (accepted : decode precision word = some nanos) : nanos < Precision.nanos.unitsPerDay := by
  unfold decode at accepted
  split at accepted
  · injection accepted with h
    subst nanos
    cases precision <;> simp [Precision.unitsPerDay, Precision.nanosPerUnit] at * <;> omega
  · contradiction

theorem day_boundary_never_decodes_to_midnight (precision : Precision) (word : Nat)
    (pastDay : precision.unitsPerDay ≤ word) : decode precision word = none := by
  simp [decode, Nat.not_lt.mpr pastDay]

theorem increasing_words_keep_chronological_order (precision : Precision) (first second : Nat)
    (ordered : first < second) (within : second < precision.unitsPerDay) :
    ∃ earlier later, decode precision first = some earlier ∧ decode precision second = some later ∧ earlier < later := by
  have firstWithin := Nat.lt_trans ordered within
  have positive : 0 < precision.nanosPerUnit := by cases precision <;> decide
  exact ⟨_, _, by simp [decode, firstWithin], by simp [decode, within], Nat.mul_lt_mul_of_pos_right ordered positive⟩

theorem nanoseconds_roundtrip_at_declared_precision (precision : Precision) (nanos : Nat)
    (insideDay : nanos < Precision.nanos.unitsPerDay) :
    decode precision (nanos / precision.nanosPerUnit) =
      some (nanos - nanos % precision.nanosPerUnit) := by
  have positive : 0 < precision.nanosPerUnit := by cases precision <;> decide
  have fullDay : precision.unitsPerDay * precision.nanosPerUnit = Precision.nanos.unitsPerDay := by
    cases precision <;> decide
  have insideUnits : nanos / precision.nanosPerUnit < precision.unitsPerDay :=
    (Nat.div_lt_iff_lt_mul positive).2 (fullDay ▸ insideDay)
  have reconstruct := Nat.div_add_mod nanos precision.nanosPerUnit
  rw [Nat.mul_comm] at reconstruct
  simp only [decode, ite_eq_left insideUnits, Option.some.injEq]
  omega

example : decode .nanos 86_400_000_000_000 = none ∧ decode .nanos 86_399_999_999_999 =
    some 86_399_999_999_999 := by decide

end Maryk.TimeOfDayStorage
