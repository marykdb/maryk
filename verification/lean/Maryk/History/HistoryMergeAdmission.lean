import Std

namespace Maryk.HistoryMergeAdmission

structure Revision where
  version : Nat
  cells : List Nat
  deleted : Bool
  deriving DecidableEq

structure Record where
  creation : Nat
  head : Nat
  revisions : List Revision
  allocations : List (Nat × Nat)
  deriving DecidableEq

def overlapVerified (archive current : Record) : Bool :=
  archive.revisions.all (fun rev => decide (current.head < rev.version ∨ rev ∈ current.revisions)) &&
  archive.allocations.all (fun event => decide (current.head < event.1 ∨ event ∈ current.allocations))

def admit (archive current : Record) : Bool :=
  if archive.creation = current.creation then overlapVerified archive current
  else archive.revisions.all (fun rev => decide (rev.version < current.creation)) &&
    archive.allocations.all (fun event => decide (event.1 < current.creation))

theorem accepted_overlap_checks_actual_history (archive current : Record)
    (same : archive.creation = current.creation) (accepted : admit archive current = true) :
    (∀ rev ∈ archive.revisions, rev.version ≤ current.head → rev ∈ current.revisions) ∧
    (∀ event ∈ archive.allocations, event.1 ≤ current.head → event ∈ current.allocations) := by
  simp only [admit, same, ite_true, overlapVerified, Bool.and_eq_true, List.all_eq_true,
    decide_eq_true_eq] at accepted
  exact ⟨fun rev member old => (accepted.1 rev member).resolve_left (Nat.not_lt_of_ge old),
    fun event member old => (accepted.2 event member).resolve_left (Nat.not_lt_of_ge old)⟩

theorem accepted_other_lifetime_ends_before_current_creation (archive current : Record)
    (different : archive.creation ≠ current.creation) (accepted : admit archive current = true) :
    (∀ rev ∈ archive.revisions, rev.version < current.creation) ∧
    (∀ event ∈ archive.allocations, event.1 < current.creation) := by
  simpa [admit, different, Bool.and_eq_true, List.all_eq_true] using accepted

theorem crossing_lifetime_with_allocation_is_rejected (archive current : Record) (event : Nat × Nat)
    (different : archive.creation ≠ current.creation) (included : event ∈ archive.allocations)
    (crosses : current.creation ≤ event.1) :
    admit archive current = false := by
  apply Bool.eq_false_iff.mpr
  intro accepted
  simp only [admit, different, ite_false, Bool.and_eq_true, List.all_eq_true,
    decide_eq_true_eq] at accepted
  exact Nat.not_lt_of_ge crosses (accepted.2 event included)

-- All staged chunks are validated before the first version group is applied.
def merge (target : List Record) (checks : List (Record × Record))
    (replay : List Record → List Record) : List Record :=
  if checks.all (fun (archive, current) => admit archive current) then replay target else target

theorem any_conflict_preserves_target_before_replay (target : List Record)
    (checks : List (Record × Record)) (replay : List Record → List Record)
    (conflict : Record × Record) (included : conflict ∈ checks)
    (failed : admit conflict.1 conflict.2 = false) :
    merge target checks replay = target := by
  have rejects : checks.all (fun (archive, current) => admit archive current) = false := by
    apply Bool.eq_false_iff.mpr
    intro accepted
    have got := List.all_eq_true.mp accepted conflict included
    simp [failed] at got
  simp [merge, rejects]

private def commonHead : Revision := ⟨3, [30], false⟩
example : admit ⟨1, 3, [⟨2, [20], false⟩, commonHead], []⟩
    ⟨1, 3, [⟨2, [12], false⟩, commonHead], []⟩ = false := by decide

end Maryk.HistoryMergeAdmission
