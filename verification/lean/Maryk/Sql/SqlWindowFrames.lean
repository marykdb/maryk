import Std

namespace Maryk.SqlWindowFrames

/-- A rank maps an already evaluated ORDER BY key into an ordered domain.
    Descending order can reverse the rank. Ties keep their multiplicity. -/
def rangeFrame (rank : α → Int) (lower upper : Int) (rows : List α) : List α :=
  ((rows.dropWhile (fun row => decide (rank row < lower))).takeWhile
    (fun row => decide (rank row ≤ upper)))

def referenceRange (rank : α → Int) (lower upper : Int) (rows : List α) : List α :=
  rows.filter (fun row => decide (lower ≤ rank row ∧ rank row ≤ upper))

private theorem dropWhile_stops_below_lower (rank : α → Int) (lower : Int) (rows : List α)
    (above : ∀ row ∈ rows, lower ≤ rank row) :
    rows.dropWhile (fun row => decide (rank row < lower)) = rows := by
  cases rows with
  | nil => rfl
  | cons row tail =>
    have h := above row (by simp)
    have notBelow : ¬ rank row < lower := by omega
    simp [List.dropWhile, notBelow]

theorem ordered_range_matches_reference (rank : α → Int) (lower upper : Int) (rows : List α)
    (sorted : rows.Pairwise (fun first second => rank first ≤ rank second)) :
    rangeFrame rank lower upper rows = referenceRange rank lower upper rows := by
  induction rows with
  | nil => rfl
  | cons row rest ih =>
    obtain ⟨headLe, tailSorted⟩ := List.pairwise_cons.mp sorted
    have sameTail := ih tailSorted
    by_cases below : rank row < lower
    · have notLower : ¬ lower ≤ rank row := by omega
      simpa [rangeFrame, referenceRange, List.dropWhile, notLower, below] using sameTail
    · have acceptsLower : lower ≤ rank row := by omega
      have tailAbove : ∀ later ∈ rest, lower ≤ rank later := fun later mem =>
        Int.le_trans acceptsLower (headLe later mem)
      have tailDrop := dropWhile_stops_below_lower rank lower rest tailAbove
      by_cases inside : rank row ≤ upper
      · have same := congrArg (List.cons row) sameTail
        simpa [rangeFrame, referenceRange, List.dropWhile, List.takeWhile, below, inside,
          acceptsLower, tailDrop] using same
      · simp [rangeFrame, referenceRange, List.dropWhile, below, inside]
        intro later present _
        have ordered := headLe later present
        omega

/-- Binary search over the monotone predicate 'still before the bound'. -/
def firstFalse (before : Nat → Bool) : Nat → Nat → Nat → Nat
  | 0, low, _ => low
  | fuel + 1, low, high =>
    if low < high then
      let mid := low + (high - low) / 2
      if before mid then firstFalse before fuel (mid + 1) high
      else firstFalse before fuel low mid
    else low

theorem binary_boundary_exact (before : Nat → Bool) (fuel low high cut : Nat)
    (left : low ≤ cut) (right : cut ≤ high) (enough : high - low ≤ fuel)
    (partitioned : ∀ index, low ≤ index → index < high → (before index = true ↔ index < cut)) :
    firstFalse before fuel low high = cut := by
  induction fuel generalizing low high with
  | zero => simp [firstFalse]; omega
  | succ fuel ih =>
    by_cases active : low < high
    · let mid := low + (high - low) / 2
      have ml : low ≤ mid := by dsimp [mid]; omega
      have mh : mid < high := by dsimp [mid]; omega
      have relation := partitioned mid ml mh
      simp only [firstFalse, ite_eq_left active, ← show mid = low + (high - low) / 2 from rfl]
      split
      · rename_i hit
        have less := relation.mp hit
        exact ih (mid + 1) high (by omega) right (by omega) fun i l r =>
          partitioned i (by omega) r
      · rename_i miss
        have atOrAbove : cut ≤ mid := Nat.le_of_not_gt (fun bad => miss (relation.mpr bad))
        exact ih low mid left atOrAbove (by omega) fun i l r =>
          partitioned i l (by omega)
    · simp [firstFalse, active]
      omega

example : rangeFrame id 2 3 [1, 2, 2, 3, 5] = [2, 2, 3] := by decide

end Maryk.SqlWindowFrames
