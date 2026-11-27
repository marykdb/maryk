import Std

namespace Maryk.OrdinaryReceiptCleanup

structure Key where
  owner : Nat
  ordinal : Nat
  deriving DecidableEq

structure Storage where
  markers : List Key
  writes : Nat
  deriving DecidableEq

/-- Data changes and their receipt marker commit in one native transaction. -/
def attempt (s : Storage) (key : Key) : Storage :=
  if key ∈ s.markers then s else ⟨key :: s.markers, s.writes + 1⟩

def clearBatch (s : Storage) (completed : List Key) : Storage :=
  { s with markers := s.markers.filter (fun key => decide (key ∉ completed)) }

def closeOwner (s : Storage) (owner : Nat) : Storage :=
  { s with markers := s.markers.filter (fun key => decide (key.owner ≠ owner)) }

theorem retry_of_committed_write_changes_no_data (s : Storage) (key : Key)
    (committed : key ∈ s.markers) : attempt s key = s := by
  simp [attempt, committed]

theorem completed_batch_preserves_unresolved_marker (s : Storage) (key : Key)
    (completed : List Key) (committed : key ∈ s.markers) (unresolved : key ∉ completed) :
    key ∈ (clearBatch s completed).markers := by
  simp [clearBatch, committed, unresolved]

theorem peer_close_preserves_unresolved_marker (s : Storage) (key : Key) (owner : Nat)
    (committed : key ∈ s.markers) (peer : key.owner ≠ owner) :
    key ∈ (closeOwner s owner).markers := by
  simp [closeOwner, committed, peer]

inductive Cleanup where
  | completed (keys : List Key)
  | close (owner : Nat)

def applyCleanup (s : Storage) : Cleanup → Storage
  | .completed keys => clearBatch s keys
  | .close owner => closeOwner s owner

def allowedWhilePending (key : Key) : Cleanup → Prop
  | .completed keys => key ∉ keys
  | .close owner => key.owner ≠ owner

theorem pending_marker_survives_every_cleanup_prefix (s : Storage) (key : Key)
    (steps : List Cleanup) (n : Nat) (committed : key ∈ s.markers)
    (allowed : ∀ step ∈ steps, allowedWhilePending key step) :
    key ∈ ((steps.take n).foldl applyCleanup s).markers := by
  induction steps generalizing s n with
  | nil => simpa using committed
  | cons head rest ih =>
    cases n with
    | zero => simpa using committed
    | succ n =>
      change key ∈ ((rest.take n).foldl applyCleanup (applyCleanup s head)).markers
      apply ih
      · have safe := allowed head (by simp)
        cases head with
        | completed keys => exact completed_batch_preserves_unresolved_marker s key keys committed safe
        | close owner => exact peer_close_preserves_unresolved_marker s key owner committed safe
      · intro step member
        exact allowed step (List.mem_cons_of_mem _ member)

-- The Kotlin queue uses an insertion-ordered set and stops at capacity.
-- Queue order and dropped cleanup work do not affect the safety property.
def restoreBatch (older current : List Key) (capacity : Nat) : List Key :=
  (older ++ current).eraseDups.take capacity

theorem failed_cleanup_does_not_enqueue_live_keys
    (older current : List Key) (capacity : Nat) (key : Key)
    (notOlder : key ∉ older) (notCurrent : key ∉ current) :
    key ∉ restoreBatch older current capacity := by
  intro queued
  have restored : key ∈ (older ++ current).eraseDups := List.mem_of_mem_take queued
  rcases List.mem_append.mp (List.mem_eraseDups.mp restored) with old | new
  · exact notOlder old
  · exact notCurrent new

theorem fresh_owners_cannot_alias (a b : Key) (fresh : a.owner ≠ b.owner) :
    a ≠ b := fun equal => fresh (congrArg Key.owner equal)

private def pending : Key := ⟨1, 2⟩
private def peer : Key := ⟨2, 2⟩

-- Clearing by ordinal alone would remove the pending receipt.
example : (attempt (closeOwner ⟨[pending, peer], 2⟩ peer.owner) pending).writes = 2 := by decide
example : (attempt ⟨[], 2⟩ pending).writes = 3 := by decide

end Maryk.OrdinaryReceiptCleanup
