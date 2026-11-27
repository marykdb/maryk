import Std

namespace Maryk.RecordInventory

structure RowIdentity where
  key : Nat
  created : Nat
  revised : Nat
  softDeleted : Bool
  deriving DecidableEq

structure Row where
  identity : RowIdentity
  value : Nat
  deriving DecidableEq

/-- The first component of a read is a commit position, the second a page
    number. Page numbers stand for advancing primary-key cursors. -/
def collectPages (readPage : Nat → Nat → List α) (reads : List (Nat × Nat)) : List α :=
  reads.flatMap fun (position, page) => readPage position page

def atOneSnapshot (readPage : Nat → Nat → List α) (position : Nat) (reads : List (Nat × Nat)) :
    List α :=
  reads.flatMap fun (_, page) => readPage position page

theorem guard_brackets_one_snapshot (readPage : Nat → Nat → List α)
    (initial final : Nat) (reads : List (Nat × Nat))
    (same : initial = final)
    (within : ∀ read ∈ reads, initial ≤ read.1 ∧ read.1 ≤ final) :
    collectPages readPage reads = atOneSnapshot readPage final reads := by
  induction reads with
  | nil => rfl
  | cons read rest ih =>
    have position : read.1 = final := by
      have bounds := within read (by simp)
      omega
    have tailBounds : ∀ item ∈ rest, initial ≤ item.1 ∧ item.1 ≤ final :=
      fun item mem => within item (List.mem_cons_of_mem read mem)
    simpa only [collectPages, atOneSnapshot, List.flatMap_cons, position] using
      congrArg (readPage final read.2 ++ ·) (ih tailBounds)

def acceptCurrentCapture (initial final : Nat) (captured : List Row) : Option (List Row) :=
  if initial = final then some captured else none

/-- When a reliable commit token is available, metadata equality cannot
    authorize publication after that token has changed. -/
theorem accepted_current_capture_matches_full_primary (readPage : Nat → Nat → List Row)
    (initial final : Nat) (reads : List (Nat × Nat)) (result : List Row)
    (within : ∀ read ∈ reads, initial ≤ read.1 ∧ read.1 ≤ final)
    (accepted : acceptCurrentCapture initial final (collectPages readPage reads) = some result) :
    result = atOneSnapshot readPage final reads := by
  unfold acceptCurrentCapture at accepted
  split at accepted
  · rename_i same
    injection accepted with equal
    exact equal.symm.trans (guard_brackets_one_snapshot readPage initial final reads same within)
  · contradiction


def inventory (rows : List Row) : List RowIdentity := rows.map Row.identity

theorem verified_inventory_matches_one_snapshot
    (readPage : Nat → Nat → List Row) (captured : List Row)
    (start finish : Nat) (rechecks : List (Nat × Nat))
    (stable : start = finish)
    (within : ∀ read ∈ rechecks, start ≤ read.1 ∧ read.1 ≤ finish)
    (verified : inventory captured = inventory (collectPages readPage rechecks)) :
    inventory captured = inventory (atOneSnapshot readPage finish rechecks) := by
  rw [verified, guard_brackets_one_snapshot readPage start finish rechecks stable within]

theorem empty_page_is_neutral (before after : List Row) :
    inventory (before ++ [] ++ after) = inventory before ++ inventory after := by
  simp [inventory]

/-- Reusing the same key and both logical versions can hide a replacement
    if the adapter supplies identities without lifetime or payload. -/
example :
    let old : Row := ⟨⟨1, 10, 12, false⟩, 4⟩
    let replacement : Row := ⟨⟨1, 10, 12, false⟩, 7⟩
    inventory [old] = inventory [replacement] ∧ [old] ≠ [replacement] := by decide

end Maryk.RecordInventory
