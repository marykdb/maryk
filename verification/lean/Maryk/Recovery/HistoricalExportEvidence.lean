import Maryk.Recovery.RecordInventory

namespace Maryk.HistoricalExportEvidence

structure Revision where
  number : Nat
  value : Nat
  allocation : Option Nat := none
  deriving DecidableEq

structure Row where
  key : Nat
  creation : Nat
  revisions : List Revision
  deriving DecidableEq

def atCutoff (cutoff : Nat) (records : List Row) : List Row :=
  records.map fun record => { record with revisions := record.revisions.filter (·.number ≤ cutoff) }

def metadata (records : List Row) : List (Nat × Nat × Option Nat) :=
  records.map fun record => (record.key, record.creation, record.revisions.getLast?.map (·.number))

def verify (exported checked : List Row) : Option (List Row) :=
  if exported = checked then some exported else none

/-- The independent primary inventory can still witness a row missing from both scans. -/
def verifiesCoverage (primary scanned : List Row) : Bool :=
  primary.all fun row => scanned.any fun seen => seen.key == row.key

theorem covered_scan_contains_each_primary_key (primary scanned : List Row)
    (covered : verifiesCoverage primary scanned = true) (row : Row) (present : row ∈ primary) :
    ∃ seen ∈ scanned, seen.key = row.key := by
  simp only [verifiesCoverage, List.all_eq_true, List.any_eq_true, beq_iff_eq] at covered
  exact covered row present

theorem accepted_export_matches_all_values_and_allocations (exported checked result : List Row)
    (accepted : verify exported checked = some result) : result = checked := by
  unfold verify at accepted
  split at accepted <;> simp_all

theorem accepted_export_matches_one_complete_history_snapshot
    (readPage : Nat → Nat → List Row) (exported result : List Row) (cutoff opening closing : Nat)
    (reads : List (Nat × Nat)) (stable : opening = closing)
    (within : ∀ read ∈ reads, opening ≤ read.1 ∧ read.1 ≤ closing)
    (accepted : verify exported (atCutoff cutoff (RecordInventory.collectPages readPage reads)) = some result) :
    result = atCutoff cutoff (RecordInventory.atOneSnapshot readPage closing reads) := by
  rw [accepted_export_matches_all_values_and_allocations _ _ _ accepted,
    RecordInventory.guard_brackets_one_snapshot readPage opening closing reads stable within]

theorem change_after_cutoff_is_invisible (cutoff : Nat) (record : Row) (later : Revision)
    (outside : cutoff < later.number) :
    atCutoff cutoff [{ record with revisions := record.revisions ++ [later] }] =
      atCutoff cutoff [record] := by
  simp [atCutoff, Nat.not_le.mpr outside]

private def original : Row := ⟨1, 8, [⟨8, 10, none⟩, ⟨9, 20, some 1⟩, ⟨10, 30, none⟩]⟩
private def replacement : Row := ⟨1, 8, [⟨8, 10, none⟩, ⟨9, 21, some 2⟩, ⟨10, 30, none⟩]⟩

example : verify [] [] = some [] ∧ verifiesCoverage [original] [] = false := by decide

example : metadata [original] = metadata [replacement] ∧
    original.revisions.getLast? = replacement.revisions.getLast? ∧
    verify [original] [replacement] = none := by decide

inductive SetDelta
  | add (path : List Nat) (member : Nat)
  | remove (path : List Nat) (member : Nat)

def changesMember (path : List Nat) (member : Nat) (present : Bool) : SetDelta → Bool
  | .add target value => if target = path ∧ value = member then true else present
  | .remove target value => if target = path ∧ value = member then false else present

def RetainsSetDeltas (encode : SetDelta → Option SetDelta) : Prop :=
  ∀ delta, encode delta = some delta

/-- Given the same decoded set deltas, history export preserves membership at every prefix,
    including for set values reached through map entries and embedded values. -/
theorem exported_set_history_preserves_membership (encode : SetDelta → Option SetDelta)
    (retains : RetainsSetDeltas encode) (path : List Nat) (member : Nat) (present : Bool)
    (deltas : List SetDelta) (count : Nat) :
    ((deltas.take count).filterMap encode).foldl (changesMember path member) present =
      (deltas.take count).foldl (changesMember path member) present := by
  have preserved : ∀ events : List SetDelta, events.filterMap encode = events := by
    intro events
    induction events with
    | nil => rfl
    | cons delta rest ih => simp [List.filterMap, retains delta, ih]
  rw [preserved]

-- Filtering additions for a nested path made a same-size replacement disappear on replay.
example :
    ([SetDelta.remove [1, 2] 3, .add [1, 2] 4].foldl (changesMember [1, 2] 4) false) = true ∧
    ([SetDelta.remove [1, 2] 3].foldl (changesMember [1, 2] 4) false) = false := by decide

end Maryk.HistoricalExportEvidence
