import Maryk.Recovery.RestoreGroups

namespace Maryk.RestoreEventPlan

/-- Source records have unique visible revision keys and allocation revision keys.
    An event may carry either kind of evidence, or both at the same revision. -/
structure Parts (Change Allocation : Type) where
  change : Option Change
  allocation : Option Allocation

variable {Change Allocation : Type}

def distinct : List Nat → List Nat
  | [] => []
  | head :: tail =>
    let rest := distinct tail
    if head ∈ rest then rest else head :: rest

@[simp] theorem mem_distinct (keys : List Nat) (revision : Nat) :
    revision ∈ distinct keys ↔ revision ∈ keys := by
  induction keys generalizing revision with
  | nil => simp [distinct]
  | cons head tail ih =>
    by_cases present : head ∈ distinct tail
    · have inTail := (ih head).mp present
      rw [distinct, ite_eq_left present, ih revision]
      exact ⟨List.mem_cons_of_mem _, fun h => (List.mem_cons.mp h).elim (fun same => same.symm ▸ inTail) id⟩
    · rw [distinct, ite_eq_right present]
      simp [ih revision]

theorem distinct_unique (keys : List Nat) : (distinct keys).Nodup := by
  induction keys with
  | nil => exact List.nodup_nil
  | cons head tail ih =>
    by_cases present : head ∈ distinct tail <;> simp [distinct, present, ih]

def revisions (changes : List (Nat × Change)) (allocations : List (Nat × Allocation)) :
    List Nat := (distinct (changes.map Prod.fst ++ allocations.map Prod.fst)).mergeSort

theorem revision_iff_declared (changes : List (Nat × Change)) (allocations : List (Nat × Allocation))
    (revision : Nat) :
    revision ∈ revisions changes allocations ↔
      (∃ change, (revision, change) ∈ changes) ∨ (∃ allocation, (revision, allocation) ∈ allocations) := by
  simp [revisions, List.mem_map]

theorem revisions_unique (changes : List (Nat × Change)) (allocations : List (Nat × Allocation)) :
    (revisions changes allocations).Nodup := by
  unfold revisions
  exact (List.mergeSort_perm _ _).nodup_iff.mpr (distinct_unique _)

theorem revisions_ascending (changes : List (Nat × Change)) (allocations : List (Nat × Allocation)) :
    (revisions changes allocations).Pairwise (· ≤ ·) := by
  unfold revisions
  refine List.Pairwise.imp (fun order => of_decide_eq_true order) (List.pairwise_mergeSort ?_ ?_ _)
  · intro a b c ab bc
    exact decide_eq_true (Nat.le_trans (of_decide_eq_true ab) (of_decide_eq_true bc))
  · intro a b
    simp [Nat.le_total]

def partsAt (changes : List (Nat × Change)) (allocations : List (Nat × Allocation))
    (revision : Nat) : Parts Change Allocation :=
  ⟨(changes.lookup revision), (allocations.lookup revision)⟩

def recordEvents (model : Nat) (changes : List (Nat × Change)) (allocations : List (Nat × Allocation)) :
    List (RestoreGroups.Event (Parts Change Allocation)) :=
  (revisions changes allocations).map fun revision => ⟨revision, model, partsAt changes allocations revision⟩

theorem event_versions_unique (model : Nat) (changes : List (Nat × Change))
    (allocations : List (Nat × Allocation)) :
    ((recordEvents model changes allocations).map RestoreGroups.Event.version).Nodup := by
  simpa [recordEvents, List.map_map, Function.comp_def] using revisions_unique changes allocations

theorem allocation_only_event_in_complete_group (model revision : Nat)
    (changes : List (Nat × Change)) (allocations : List (Nat × Allocation))
    (allocation : Allocation) (otherRecords : List (RestoreGroups.Event (Parts Change Allocation)))
    (declared : (revision, allocation) ∈ allocations)
    (noChange : changes.lookup revision = none) (value : allocations.lookup revision = some allocation) :
    (⟨revision, model, ⟨none, some allocation⟩⟩ : RestoreGroups.Event (Parts Change Allocation)) ∈
      RestoreGroups.eventsAt revision (recordEvents model changes allocations ++ otherRecords) := by
  apply (RestoreGroups.event_in_exact_revision_group ..).mpr
  refine ⟨List.mem_append_left _ ?_, rfl⟩
  apply List.mem_map.mpr
  exact ⟨revision, (revision_iff_declared ..).mpr (Or.inr ⟨allocation, declared⟩),
    by simp [partsAt, noChange, value]⟩

example :
    revisions [(1, 10), (4, 40)] [(1, 100), (3, 300), (4, 400)] = [1, 3, 4] := by cbv

end Maryk.RestoreEventPlan
