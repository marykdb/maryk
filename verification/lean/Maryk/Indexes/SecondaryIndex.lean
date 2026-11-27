import Maryk.Indexes.SetIndexHistory

namespace Maryk.SecondaryIndex

set_option autoImplicit false

open Maryk.OrderedCatchUp (Key Revision)
open Maryk.SetIndexHistory (SetSnapshot indexedAt snapshotAt rebuildMember)

/-- A qualifier includes the descriptor, encoded value, and owning record key. -/
abbrev Entry (Value : Type) := Key × Value

def primaryEntries {Value : Type} (visible : Bool) (stored : List Value) : List Value :=
  if visible then stored else []

def difference {Value : Type} [DecidableEq Value] (before after : List Value) : List Value :=
  before.filter fun value => decide (value ∉ after)

/-- Apply the physical index puts and clears for one record. -/
def applyDelta {Value : Type} [DecidableEq Value] (stored : Entry Value → Prop)
    (key : Key) (before after : List Value) (entry : Entry Value) : Prop :=
  (stored entry ∧ (entry.1 ≠ key ∨ entry.2 ∉ difference before after)) ∨
    (entry.1 = key ∧ entry.2 ∈ difference after before)

theorem delta_matches_primary {Value : Type} [DecidableEq Value]
    (stored : Entry Value → Prop) (key : Key) (before after : List Value)
    (consistent : ∀ value, stored (key, value) ↔ value ∈ before) (entry : Entry Value) :
    applyDelta stored key before after entry ↔
      if entry.1 = key then entry.2 ∈ after else stored entry := by
  rcases entry with ⟨owner, value⟩
  by_cases same : owner = key
  · subst owner
    simp only [applyDelta, difference, List.mem_filter, decide_eq_true_eq, consistent, ite_true,
      true_and]
    by_cases old : value ∈ before <;> by_cases new : value ∈ after <;> simp [old, new]
  · simp [applyDelta, same]

theorem visibility_change_updates_membership {Value : Type} [DecidableEq Value]
    (stored : Entry Value → Prop) (key : Key) (wasVisible isVisible : Bool)
    (before after : List Value)
    (consistent : ∀ value, stored (key, value) ↔ value ∈ primaryEntries wasVisible before)
    (value : Value) :
    applyDelta stored key (primaryEntries wasVisible before) (primaryEntries isVisible after)
      (key, value) ↔ isVisible = true ∧ value ∈ after := by
  rw [delta_matches_primary stored key _ _ consistent]
  cases isVisible <;> simp [primaryEntries]

structure RowWrite (Value : Type) where
  key : Key
  visible : Bool
  entries : List Value

def replaceRow {Value : Type} (primary : Key → List Value) (write : RowWrite Value) :
    Key → List Value :=
  fun key => if key = write.key then primaryEntries write.visible write.entries else primary key

def maintainRows {Value : Type} [DecidableEq Value]
    (primary : Key → List Value) (stored : Entry Value → Prop) :
    List (RowWrite Value) → (Entry Value → Prop)
  | [] => stored
  | write :: rest =>
    let next := replaceRow primary write
    let index := applyDelta stored write.key (primary write.key) (next write.key)
    maintainRows next index rest

theorem every_mutation_prefix_matches_primary {Value : Type} [DecidableEq Value]
    (writes : List (RowWrite Value)) (primary : Key → List Value) (stored : Entry Value → Prop)
    (consistent : ∀ entry, stored entry ↔ entry.2 ∈ primary entry.1)
    (entry : Entry Value) :
    maintainRows primary stored writes entry ↔
      entry.2 ∈ (writes.foldl replaceRow primary) entry.1 := by
  induction writes generalizing primary stored with
  | nil => exact consistent entry
  | cons write rest ih =>
    simp only [maintainRows, List.foldl_cons]
    apply ih
    intro candidate
    rw [delta_matches_primary stored write.key _ _ (fun value => consistent (write.key, value))]
    by_cases same : candidate.1 = write.key
    · simp [replaceRow, same]
    · simpa [replaceRow, same] using consistent candidate

/-- The root-scalar/composite fast path may skip a descriptor when all its
    dependencies still have the same primary values. -/
theorem unchanged_components_keep_index_values {Field FieldValue Value : Type}
    (dependencies : List Field) (before after : Field → FieldValue)
    (encode : List FieldValue → List Value)
    (unchanged : ∀ field ∈ dependencies, before field = after field) :
    encode (dependencies.map before) = encode (dependencies.map after) :=
  congrArg encode (List.map_congr_left unchanged)

/-- Repair enumerates each retained row and emits its visible qualifiers. -/
def rebuildCurrent {Value : Type} (rows : List (Key × Bool × List Value)) : List (Entry Value) :=
  rows.flatMap fun (key, visible, values) =>
    (primaryEntries visible values).map fun value => (key, value)

theorem repair_matches_primary {Value : Type}
    (rows : List (Key × Bool × List Value)) (key : Key) (value : Value) :
    (key, value) ∈ rebuildCurrent rows ↔
      ∃ values, (key, true, values) ∈ rows ∧ value ∈ values := by
  simp only [rebuildCurrent, List.mem_flatMap]
  constructor
  · rintro ⟨⟨owner, visible, values⟩, row, entry⟩
    rcases List.mem_map.mp entry with ⟨member, present, equal⟩
    cases visible
    · simp [primaryEntries] at present
    · cases equal
      exact ⟨values, row, present⟩
  · rintro ⟨values, row, member⟩
    exact ⟨(key, true, values), row, List.mem_map.mpr ⟨value, member, rfl⟩⟩

theorem check_complete_iff_primary_membership {Value : Type} [DecidableEq Value]
    (expected stored : List (Entry Value)) :
    (difference expected stored = [] ∧ difference stored expected = []) ↔
      ∀ entry, entry ∈ expected ↔ entry ∈ stored := by
  have noneMissing (left right : List (Entry Value)) :
      difference left right = [] ↔ ∀ entry ∈ left, entry ∈ right := by
    rw [List.eq_nil_iff_forall_not_mem]
    constructor
    · intro empty entry present
      by_cases member : entry ∈ right
      · exact member
      · exact False.elim (empty entry (by simp [difference, present, member]))
    · intro subset entry present
      have evidence : entry ∈ left ∧ entry ∉ right := by
        simpa [difference] using present
      exact evidence.2 (subset entry evidence.1)
  rw [noneMissing, noneMissing]
  exact ⟨fun ⟨missing, unexpected⟩ entry => ⟨missing entry, unexpected entry⟩,
    fun equal => ⟨fun entry => (equal entry).mp, fun entry => (equal entry).mpr⟩⟩

/-- A whole-index rebuild is pointwise. Each qualifier's membership is
    derived from the corresponding full primary state at that revision. -/
def membershipHistory {Value : Type} [DecidableEq Value]
    (entry : Entry Value) (snapshots : List (Revision × List (Entry Value))) : List SetSnapshot :=
  snapshots.map fun (revision, entries) => ⟨revision, fun _ => decide (entry ∈ entries)⟩

theorem historical_repair_matches_primary {Value : Type} [DecidableEq Value]
    (entry : Entry Value) (snapshots : List (Revision × List (Entry Value)))
    (newestFirst : snapshots.Pairwise (fun newer older => older.1 ≤ newer.1))
    (asOf : Revision) :
    let evidence := membershipHistory entry snapshots
    indexedAt (fun _ => false) (rebuildMember (fun _ => false) 0 evidence) asOf 0 =
      ((snapshots.find? fun snapshot => decide (snapshot.1 ≤ asOf)).any
        fun snapshot => decide (entry ∈ snapshot.2)) := by
  have ordered : (membershipHistory entry snapshots).Pairwise
      (fun newer older => older.revision ≤ newer.revision) := by
    simpa [membershipHistory, List.pairwise_map] using newestFirst
  dsimp only
  rw [Maryk.SetIndexHistory.rebuild_from_snapshots_matches_primary
    (fun _ => false) _ ordered asOf 0]
  simp only [snapshotAt, membershipHistory, List.find?_map, Function.comp_def]
  cases snapshots.find? (fun snapshot => decide (snapshot.1 ≤ asOf)) <;> rfl

example : difference [1, 1, 2, 3, 4, 5] [1, 3, 4, 6] = [2, 5] := by decide
example : rebuildCurrent [(1, false, [7]), (2, true, [7])] = [(2, 7)] := by decide
example : difference [(1, 7)] [(2, 7)] = [(1, 7)] ∧
    difference [(2, 7)] [(1, 7)] = [(2, 7)] := by decide

end Maryk.SecondaryIndex
