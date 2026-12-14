import Std

namespace Maryk.HistoricMarkers

/-- One retained index qualifier, after decoding its revision and value. -/
structure Marker where
  revision : Nat
  state : Option Bool
  deriving DecidableEq

def eligible (cutoff : Nat) (marker : Marker) : Bool :=
  decide (marker.revision ≤ cutoff) && marker.state.isSome

def firstEligible (cutoff : Nat) (markers : List Marker) : Option Marker :=
  markers.find? (eligible cutoff)

/-- Independent specification. A selected marker is eligible and every
    eligible marker for this qualifier is at least as old. -/
def IsLatest (cutoff : Nat) (markers : List Marker) : Option Marker → Prop
  | none => ∀ row ∈ markers, eligible cutoff row = false
  | some selected =>
      selected ∈ markers ∧ eligible cutoff selected = true ∧
      ∀ row ∈ markers, eligible cutoff row = true → row.revision ≤ selected.revision

theorem first_eligible_is_latest (cutoff : Nat) (markers : List Marker)
    (newestFirst : markers.Pairwise (fun a b => b.revision ≤ a.revision)) :
    IsLatest cutoff markers (firstEligible cutoff markers) := by
  induction markers with
  | nil => simp [firstEligible, IsLatest]
  | cons head tail ih =>
    obtain ⟨headBound, tailOrdered⟩ := List.pairwise_cons.mp newestFirst
    by_cases h : eligible cutoff head = true
    · simp only [firstEligible, List.find?_cons, h, IsLatest]
      refine ⟨by simp, trivial, ?_⟩
      intro row member _
      rcases List.mem_cons.mp member with rfl | inTail
      · exact Nat.le_refl _
      · exact headBound row inTail
    · have skip : eligible cutoff head = false := Bool.eq_false_iff.mpr h
      have rest := ih tailOrdered
      simp only [firstEligible, List.find?_cons, skip]
      change IsLatest cutoff (head :: tail) (firstEligible cutoff tail)
      cases hrest : firstEligible cutoff tail with
      | none =>
        rw [hrest] at rest
        intro row member
        rcases List.mem_cons.mp member with rfl | inTail
        · exact skip
        · exact rest row inTail
      | some selected =>
        rw [hrest] at rest
        obtain ⟨found, valid, bound⟩ := rest
        refine ⟨List.mem_cons_of_mem _ found, valid, ?_⟩
        intro row member accepted
        rcases List.mem_cons.mp member with rfl | inTail
        · simp [skip] at accepted
        · exact bound row inTail accepted

/-- The first eligible row settles the qualifier across physical batches,
    including when that row is a removal. -/
theorem first_across_batches (cutoff : Nat) (first next : List Marker) :
    firstEligible cutoff (first ++ next) =
      (firstEligible cutoff first).or (firstEligible cutoff next) := by
  exact List.find?_append

/-- In a descending index scan the physical revisions of a qualifier arrive
    oldest first. Each eligible marker replaces the previous one, including
    a removal. Rejected rows leave the pending selection unchanged. -/
def replaceEligible (cutoff : Nat) (pending : Option Marker) (row : Marker) : Option Marker :=
  if eligible cutoff row then some row else pending

theorem reverse_selection_agrees (cutoff : Nat) (markers : List Marker) :
    markers.reverse.foldl (replaceEligible cutoff) none = firstEligible cutoff markers := by
  induction markers with
  | nil => rfl
  | cons head tail ih =>
    rw [List.reverse_cons, List.foldl_append, ih]
    cases h : eligible cutoff head <;> simp [replaceEligible, firstEligible, h]

/-- An arbitrary split of the reverse scan can carry just one pending marker
    across the read boundary. The last batch can end at the end of the range. -/
theorem reverse_batches_select_latest (cutoff : Nat) (markers first next : List Marker)
    (newestFirst : markers.Pairwise (fun a b => b.revision ≤ a.revision))
    (split : markers.reverse = first ++ next) :
    IsLatest cutoff markers
      (next.foldl (replaceEligible cutoff) (first.foldl (replaceEligible cutoff) none)) := by
  rw [← List.foldl_append, ← split, reverse_selection_agrees]
  exact first_eligible_is_latest cutoff markers newestFirst

def admit (cutoff : Nat) (selected : Option Marker) (row : Marker) : Option Marker :=
  if eligible cutoff row then
    match selected with
    | none => some row
    | some best => if best.revision < row.revision then some row else selected
  else selected

def greatestEligible (cutoff : Nat) (markers : List Marker) : Option Marker :=
  markers.foldl (admit cutoff) none

theorem record_latest_step (cutoff : Nat) (previous : List Marker) (row : Marker)
    (selected : Option Marker) (correct : IsLatest cutoff previous selected) :
    IsLatest cutoff (previous ++ [row]) (admit cutoff selected row) := by
  cases selected with
  | none =>
    by_cases h : eligible cutoff row = true
    · simp only [admit, h, IsLatest]
      refine ⟨by simp, h, ?_⟩
      intro other member accepted
      rcases List.mem_append.mp member with prior | last
      · simp [correct other prior] at accepted
      · simp [List.mem_singleton.mp last]
    · have rejected := Bool.eq_false_iff.mpr h
      simp only [admit, rejected, IsLatest]
      intro other member
      rcases List.mem_append.mp member with prior | last
      · exact correct other prior
      · simpa using (List.mem_singleton.mp last ▸ rejected)
  | some best =>
    obtain ⟨present, valid, maxBefore⟩ := correct
    by_cases h : eligible cutoff row = true
    · by_cases newer : best.revision < row.revision
      · simp only [admit, h, newer, ite_true, IsLatest]
        refine ⟨by simp, trivial, ?_⟩
        intro other member accepted
        rcases List.mem_append.mp member with prior | last
        · exact Nat.le_trans (maxBefore other prior accepted) (Nat.le_of_lt newer)
        · simp [List.mem_singleton.mp last]
      · simp only [admit, h, newer, ite_false, IsLatest]
        refine ⟨List.mem_append_left _ present, valid, ?_⟩
        intro other member accepted
        rcases List.mem_append.mp member with prior | last
        · exact maxBefore other prior accepted
        · rw [List.mem_singleton.mp last]
          exact Nat.le_of_not_gt newer
    · have rejected := Bool.eq_false_iff.mpr h
      simp only [admit, rejected, IsLatest]
      refine ⟨List.mem_append_left _ present, valid, ?_⟩
      intro other member accepted
      rcases List.mem_append.mp member with prior | last
      · exact maxBefore other prior accepted
      · simp [List.mem_singleton.mp last, rejected] at accepted

theorem greatest_across_batches (cutoff : Nat) (previous remaining : List Marker)
    (selected : Option Marker) (correct : IsLatest cutoff previous selected) :
    IsLatest cutoff (previous ++ remaining) (remaining.foldl (admit cutoff) selected) := by
  induction remaining generalizing previous selected with
  | nil => simpa using correct
  | cons row remaining ih =>
    simpa [List.append_assoc] using
      ih (previous ++ [row]) (admit cutoff selected row) (record_latest_step cutoff previous row selected correct)

theorem greatest_eligible_is_latest (cutoff : Nat) (markers : List Marker) :
    IsLatest cutoff markers (greatestEligible cutoff markers) := by
  simpa [greatestEligible] using greatest_across_batches cutoff [] markers none (by simp [IsLatest])

theorem latest_unique (cutoff : Nat) (markers : List Marker) (a b : Option Marker)
    (hₐ : IsLatest cutoff markers a) (hᵦ : IsLatest cutoff markers b)
    (unique : ∀ x ∈ markers, ∀ y ∈ markers, x.revision = y.revision → x = y) :
    a = b := by
  cases a with
  | none =>
    cases b with
    | none => rfl
    | some y =>
      obtain ⟨member, valid, _⟩ := hᵦ
      simp [hₐ y member] at valid
  | some x =>
    cases b with
    | none =>
      obtain ⟨member, valid, _⟩ := hₐ
      simp [hᵦ x member] at valid
    | some y =>
      obtain ⟨xIn, xValid, xBound⟩ := hₐ
      obtain ⟨yIn, yValid, yBound⟩ := hᵦ
      exact congrArg some (unique x xIn y yIn
        (Nat.le_antisymm (yBound x xIn xValid) (xBound y yIn yValid)))

theorem selection_algorithms_agree (cutoff : Nat) (markers : List Marker)
    (newestFirst : markers.Pairwise (fun a b => b.revision ≤ a.revision))
    (unique : ∀ x ∈ markers, ∀ y ∈ markers, x.revision = y.revision → x = y) :
    firstEligible cutoff markers = greatestEligible cutoff markers :=
  latest_unique cutoff markers _ _ (first_eligible_is_latest cutoff markers newestFirst)
    (greatest_eligible_is_latest cutoff markers) unique

private def history : List Marker :=
  [⟨40, some true⟩, ⟨30, none⟩, ⟨20, some false⟩, ⟨10, some true⟩]

-- Settling on a malformed row loses the valid removal below it.
example : history.find? (fun row => decide (row.revision ≤ 30)) =
    some ⟨30, none⟩ := by decide

example : firstEligible 30 history = some ⟨20, some false⟩ := by decide
example : greatestEligible 30 history.reverse = some ⟨20, some false⟩ := by decide
example : history.reverse.foldl (replaceEligible 30) none = some ⟨20, some false⟩ := by decide
example : firstEligible 19 history = some ⟨10, some true⟩ := by decide

end Maryk.HistoricMarkers
