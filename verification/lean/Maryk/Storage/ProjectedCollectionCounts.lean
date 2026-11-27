import Std

namespace Maryk.ProjectedCollectionCounts

/-- The address names one collection. A whole nested value can be selected
    under a parent whose entry set is only partially selected. -/
inductive Coverage
  | projected
  | whole
  deriving DecidableEq

def readCollection (coverage : Coverage) (declared : Nat) (decoded : List α) : Option (List α) :=
  if coverage = .whole ∧ decoded.length ≠ declared then none else some decoded

theorem whole_collection_has_declared_size (declared : Nat) (decoded returned : List α)
    (read : readCollection .whole declared decoded = some returned) :
    returned = decoded ∧ returned.length = declared := by
  unfold readCollection at read
  split at read
  · contradiction
  · simp_all

theorem dropped_tail_is_rejected (source : List α) (limit : Nat) (missing : limit < source.length) :
    readCollection .whole source.length (source.take limit) = none := by
  have shorter : min limit source.length ≠ source.length := by omega
  simp [readCollection, shorter]

theorem partial_projection_preserves_visible_entries (source : List α) (selected : α → Bool) :
    readCollection .projected source.length (source.filter selected) = some (source.filter selected) := by
  simp [readCollection]

/-- A list item must be in the declared interval and cannot create an
    unfilled gap. Additional subfields may populate an existing position. -/
def validListPosition (count materialized position : Nat) : Prop :=
  position < count ∧ position ≤ materialized

theorem accepted_append_keeps_the_count_bound (count materialized position : Nat)
    (valid : validListPosition count materialized position) (next : position = materialized) :
    materialized + 1 ≤ count := by
  unfold validListPosition at valid
  omega

inductive Parent
  | absent
  | deleted
  | count (size : Nat)

/-- An absent parent can have no live child. A deleted parent's retained
    raw children are outside the logical view. -/
def readSubtree (header : Parent) (decoded : List α) : Option (Option (List α)) :=
  match header with
  | .absent => if decoded.isEmpty then some none else none
  | .deleted => some none
  | .count size => (readCollection .whole size decoded).map some

theorem live_items_require_parent_count (item : α) (rest : List α) :
    readSubtree .absent (item :: rest) = none := rfl

theorem deleted_parent_hides_retained_items (retained : List α) :
    readSubtree .deleted retained = some none := rfl

inductive EmbeddedMarker
  | missing
  | deleted
  | present

def readEmbedded (selected : Bool) (marker : EmbeddedMarker) (physicalChildren : List α) : Option (Option (List α)) :=
  if !selected then some none else
    match marker with
    | .missing => if physicalChildren.isEmpty then some none else none
    | .deleted => some none
    | .present => some (some physicalChildren)

theorem selected_embedded_child_requires_existence_marker (child : α) (rest : List α) :
    readEmbedded true .missing (child :: rest) = none := rfl

theorem deleted_embedded_marker_suppresses_old_children (retained : List α) :
    readEmbedded true .deleted retained = some none := rfl

theorem unselected_embedded_branch_is_skipped (marker : EmbeddedMarker) (children : List α) :
    readEmbedded false marker children = some none := rfl

theorem empty_embedded_value_and_absence_are_distinct :
    readEmbedded (α := α) true .present [] ≠ readEmbedded true .missing [] := by
  simp [readEmbedded]

example :
    readCollection .projected 2 [11] = some [11] ∧ readCollection .whole 2 [11] = none := by decide

end Maryk.ProjectedCollectionCounts
