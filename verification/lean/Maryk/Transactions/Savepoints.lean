import Std

namespace Maryk.Savepoints

structure Marker where
  ordinal : Nat
  position : Nat
  deriving DecidableEq

structure Staging (Operation : Type) where
  journal : List Operation
  markers : List Marker

variable {Operation State Failure : Type}

def trim (staging : Staging Operation) (marker : Marker) (release : Bool) : Staging Operation :=
  ⟨staging.journal.take marker.position,
    staging.markers.filter (fun candidate =>
      decide (candidate.ordinal < marker.ordinal ∨ (!release = true ∧ candidate = marker)))⟩

def scopedFailure (staging : Staging Operation) (marker : Marker) (failure : Failure) :
    Failure × Staging Operation :=
  (failure, if marker ∈ staging.markers then trim staging marker true else staging)

theorem rollback_restores_journal_prefix (kept discarded : List Operation)
    (markers : List Marker) (marker : Marker) (position : marker.position = kept.length) :
    (trim ⟨kept ++ discarded, markers⟩ marker false).journal = kept := by
  simp [trim, position]

theorem rollback_invalidates_descendant (staging : Staging Operation) (marker descendant : Marker)
    (later : marker.ordinal < descendant.ordinal) :
    descendant ∉ (trim staging marker false).markers := by
  intro found
  have h := (List.mem_filter.mp found).2
  simp at h
  rcases h with before | same
  · omega
  · subst descendant
    omega

theorem explicit_rollback_keeps_its_marker (staging : Staging Operation) (marker : Marker)
    (active : marker ∈ staging.markers) :
    marker ∈ (trim staging marker false).markers := by
  simp [trim, active]

theorem scoped_rollback_releases_its_marker (staging : Staging Operation) (marker : Marker) :
    marker ∉ (trim staging marker true).markers := by
  simp [trim]

theorem commit_after_rollback_replays_only_retained_operations
    (applyOperation : State → Operation → State) (initial : State)
    (kept discarded : List Operation) (markers : List Marker) (marker : Marker)
    (position : marker.position = kept.length) :
    (trim ⟨kept ++ discarded, markers⟩ marker false).journal.foldl applyOperation initial =
      kept.foldl applyOperation initial := by
  rw [rollback_restores_journal_prefix kept discarded markers marker position]

/-- When an outer rollback already invalidated a scoped marker, its unwind
    leaves the journal alone and propagates the callback error. -/
theorem failure_after_outer_rollback (staging : Staging Operation) (outer inner : Marker)
    (nested : outer.ordinal < inner.ordinal) (original : Failure) :
    scopedFailure (trim staging outer false) inner original =
      (original, trim staging outer false) := by
  simp [scopedFailure, rollback_invalidates_descendant staging outer inner nested]

theorem active_scoped_failure_discards_suffix (kept discarded : List Operation)
    (markers : List Marker) (marker : Marker) (original : Failure)
    (active : marker ∈ markers) (position : marker.position = kept.length) :
    let result := scopedFailure ⟨kept ++ discarded, markers⟩ marker original
    result.1 = original ∧ result.2.journal = kept ∧ marker ∉ result.2.markers := by
  simp [scopedFailure, trim, active, position]

-- Zero operations between markers do not make the inner marker reusable.
example : Marker.mk 2 1 ∉ (trim ⟨[10], [Marker.mk 1 1, Marker.mk 2 1]⟩ (Marker.mk 1 1) false).markers := by
  decide

end Maryk.Savepoints
