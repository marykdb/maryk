import Maryk.Values.CurrentTimestampStorage

namespace Maryk.FilterPrecision

open Maryk.CurrentTimestampStorage (quantize)

/-- The index and Protobuf use the declared precision cell, also before the epoch. -/
theorem quantization_preserves_cell (width operand : Int) (positive : 0 < width) :
    quantize width operand / width = operand / width := by
  exact Int.mul_ediv_cancel _ (by omega)

theorem equality_matches_the_index_cell (width stored operand : Int)
    (positive : 0 < width) (aligned : width ∣ stored) :
    (stored = quantize width operand) ↔ stored / width = operand / width := by
  constructor
  · intro same
    rw [same, quantization_preserves_cell width operand positive]
  · intro sameCell
    unfold quantize
    rw [← sameCell, Int.ediv_mul_cancel aligned]

theorem strict_bound_matches_the_index_cell (width stored operand : Int)
    (positive : 0 < width) (aligned : width ∣ stored) :
    (stored < quantize width operand) ↔ stored / width < operand / width := by
  unfold quantize
  constructor
  · intro earlier
    rw [← Int.ediv_mul_cancel aligned] at earlier
    exact (Int.mul_lt_mul_right positive).1 earlier
  · intro earlier
    have earlierWord := (Int.mul_lt_mul_right positive).2 earlier
    simpa [Int.ediv_mul_cancel aligned] using earlierWord

/-- Comparing an unrounded threshold at the residual filter used to disagree
    with the index and with a query that travelled over the wire. -/
example :
    let width := 1000000
    let operand := -234568
    let stored := -1000000
    stored < operand ∧ stored = quantize width operand ∧ ¬ (stored < quantize width operand) := by
  decide

end Maryk.FilterPrecision
