import Std

namespace Maryk.AllocationHistory

structure Lifetime where
  creation : Nat
  issued : Nat
  live : List Nat
  deriving DecidableEq

def allocate (limit : Nat) (state : Lifetime) : Option Lifetime :=
  if state.issued < limit then
    some { state with issued := state.issued + 1, live := (state.issued + 1) :: state.live }
  else none

def clearEntries (state : Lifetime) : Lifetime := { state with live := [] }

def assignExplicit (state : Lifetime) (key : Nat) : Lifetime :=
  { state with issued := max state.issued key, live := key :: state.live }

theorem allocation_after_temporary_assignment_exceeds_explicit_key
    (limit key : Nat) (before after : Lifetime)
    (allocated : allocate limit (clearEntries (assignExplicit before key)) = some after) :
    key < after.issued := by
  unfold allocate at allocated
  split at allocated
  · cases allocated
    exact Nat.lt_succ_of_le (Nat.le_max_right before.issued key)
  · simp at allocated

def mergeEvidence (state : Lifetime) (owner maximum : Nat) : Lifetime :=
  if state.creation = owner then { state with issued := max state.issued maximum } else state

theorem clear_preserves_next_allocation (limit : Nat) (state : Lifetime) :
    (allocate limit (clearEntries state)).map Lifetime.issued =
      (allocate limit state).map Lifetime.issued := by
  by_cases hasCapacity : state.issued < limit <;> simp [allocate, clearEntries, hasCapacity]

theorem consumed_id_cannot_be_reallocated_after_clear (limit : Nat) (first second : Lifetime)
    (subsequent : allocate limit (clearEntries first) = some second) :
    first.issued < second.issued := by
  unfold allocate at subsequent
  split at subsequent
  · cases subsequent
    simp [clearEntries]
  · simp at subsequent

theorem exhausted_watermark_cannot_wrap (limit : Nat) (state : Lifetime)
    (exhausted : state.issued = limit) :
    allocate limit (clearEntries state) = none := by
  simp [allocate, clearEntries, exhausted]

def publishAllocation (before : Lifetime) (result : Option Lifetime) : Lifetime :=
  result.getD before

theorem rejected_staging_preserves_watermark (limit : Nat) (before staged : Lifetime)
    (exhausted : staged.issued = limit) :
    publishAllocation before (allocate limit (clearEntries staged)) = before := by
  simp [publishAllocation, exhausted_watermark_cannot_wrap limit staged exhausted]

theorem old_lifetime_evidence_is_ignored (state : Lifetime) (owner maximum : Nat)
    (other : state.creation ≠ owner) :
    mergeEvidence state owner maximum = state := by
  simp [mergeEvidence, other]

theorem matching_evidence_is_idempotent (state : Lifetime) (owner maximum : Nat) :
    mergeEvidence (mergeEvidence state owner maximum) owner maximum =
      mergeEvidence state owner maximum := by
  by_cases same : state.creation = owner
  · simp [mergeEvidence, same, Nat.max_assoc]
  · simp [mergeEvidence, same]

structure Evidence where
  owner : Nat
  revision : Nat
  issued : Nat

def historyAt (owner cutoff : Nat) (history : List Evidence) : Nat :=
  (history.filter (fun event => event.owner == owner && decide (event.revision < cutoff)))
    |>.foldl (fun greatest event => max greatest event.issued) 0

/-- Backup's cutoff is exclusive, independently of record value history. -/
theorem event_at_cutoff_does_not_advance_counter (owner cutoff issued : Nat) (history : List Evidence) :
    historyAt owner cutoff (⟨owner, cutoff, issued⟩ :: history) = historyAt owner cutoff history := by
  simp [historyAt]

theorem restored_history_preserves_next_key (source target : Lifetime) (history : List Evidence)
    (cutoff limit : Nat) (sameOwner : target.creation = source.creation)
    (complete : historyAt source.creation cutoff history = source.issued)
    (targetNotAhead : target.issued ≤ source.issued) :
    let restored := mergeEvidence target source.creation (historyAt source.creation cutoff history)
    (allocate limit restored).map Lifetime.issued = (allocate limit source).map Lifetime.issued := by
  have counter : (mergeEvidence target source.creation (historyAt source.creation cutoff history)).issued = source.issued := by
    simp [mergeEvidence, sameOwner, complete, Nat.max_eq_right targetNotAhead]
  dsimp only
  by_cases hasCapacity : source.issued < limit <;> simp [allocate, counter, hasCapacity]

/-- A value-only archive of an empty map forgets an allocated ID. -/
example : allocate 7 ⟨2, 4, []⟩ = some ⟨2, 5, [5]⟩ ∧
    allocate 7 ⟨2, 0, []⟩ = some ⟨2, 1, [1]⟩ := by decide

def replayAllocatedKey (cache : List Nat) (sourceKey : Nat) : List Nat :=
  sourceKey :: cache

theorem committed_key_reconstructs_live_map (source next : Lifetime) (limit : Nat)
    (allocated : allocate limit source = some next) :
    replayAllocatedKey source.live next.issued = next.live := by
  unfold allocate at allocated
  split at allocated
  · cases allocated
    rfl
  · simp at allocated

theorem following_removal_observes_committed_key (source next : Lifetime) (limit : Nat)
    (allocated : allocate limit source = some next) (removed : Nat) :
    (replayAllocatedKey source.live next.issued).filter (· != removed) =
      next.live.filter (· != removed) := by
  rw [committed_key_reconstructs_live_map source next limit allocated]

-- A cache containing key 1 cannot infer that the source already issued keys 2 and 3.
example : replayAllocatedKey (replayAllocatedKey [1] 2) 4 ≠ [4, 1] := by decide
example : replayAllocatedKey [1] 4 = [4, 1] := by decide

end Maryk.AllocationHistory
