import Maryk.Replay.OrderedCatchUp

namespace Maryk.ProjectedMapReplay

set_option autoImplicit false

open Maryk.OrderedCatchUp

/-- Change or delete an existing entry using the qualifier stored by the engine. -/
def editEntry {Key Qualifier Value : Type} [DecidableEq Qualifier]
    (encode : Key → Qualifier) (target : Qualifier) (edit : Value → Option Value)
    (entries : List (Key × Value)) : List (Key × Value) :=
  entries.filterMap fun (key, value) =>
    if encode key = target then (edit value).map (key, ·) else some (key, value)

def projectKeys {Key Qualifier Value : Type} (encode : Key → Qualifier)
    (selected : Qualifier → Bool) (entries : List (Key × Value)) : List (Key × Value) :=
  entries.filter fun entry => selected (encode entry.1)

theorem projected_edit_agrees_with_stored_edit {Key Qualifier Value : Type} [DecidableEq Qualifier]
    (encode : Key → Qualifier) (selected : Qualifier → Bool) (target : Qualifier)
    (edit : Value → Option Value) (entries : List (Key × Value)) :
    editEntry encode target edit (projectKeys encode selected entries) =
      projectKeys encode selected (editEntry encode target edit entries) := by
  induction entries with
  | nil => rfl
  | cons head rest ih =>
    obtain ⟨key, value⟩ := head
    cases selectedKey : selected (encode key) <;>
      by_cases matching : encode key = target <;>
      cases edited : edit value <;>
      simp_all [editEntry, projectKeys]

theorem equivalent_reference_updates_same_entry {Key Qualifier Value : Type} [DecidableEq Qualifier]
    (encode : Key → Qualifier) (first second : Key) (edit : Value → Option Value)
    (entries : List (Key × Value)) (same : encode first = encode second) :
    editEntry encode (encode first) edit entries = editEntry encode (encode second) edit entries := by
  rw [same]

theorem projected_canonical_insertion {Key Qualifier Value : Type}
    (encode : Key → Qualifier) (selected : Qualifier → Bool) (target : Qualifier)
    (canonical : Key) (value : Value) (entries : List (Key × Value))
    (identityPreserved : encode canonical = target) :
    projectKeys encode selected (entries ++ [(canonical, value)]) =
      projectKeys encode selected entries ++ (if selected target then [(canonical, value)] else []) := by
  cases keep : selected target <;> simp [projectKeys, List.filter_append, identityPreserved, keep]

def normalizeEntries {Key Value : Type} (normalize : Key → Key)
    (entries : List (Key × Value)) : List (Key × Value) :=
  entries.map fun (key, value) => (normalize key, value)

theorem projected_replacement_preserves_normalized_identity {Key Qualifier Value : Type}
    (normalize : Key → Key) (encode : Key → Qualifier) (selected : Qualifier → Bool)
    (entries : List (Key × Value)) (roundTrip : ∀ key, encode (normalize key) = encode key) :
    normalizeEntries normalize (projectKeys encode selected entries) =
      projectKeys encode selected (normalizeEntries normalize entries) := by
  induction entries with
  | nil => rfl
  | cons entry rest ih =>
    obtain ⟨key, value⟩ := entry
    cases keep : selected (encode key) <;> simp_all [normalizeEntries, projectKeys]

theorem normalized_live_addition_matches_opening_prefix {K Qualifier Value : Type}
    (normalize : K → K) (encode : K → Qualifier) (selected : Qualifier → Bool)
    (source : Row (List (K × Value))) (occurrences arrived : Nat)
    (roundTrip : ∀ key, encode (normalize key) = encode key) :
    let live := { source with payload := projectKeys encode selected (normalizeEntries normalize source.payload) }
    let opening := { source with payload := normalizeEntries normalize (projectKeys encode selected source.payload) }
    replay [] (appendEdits 0 ((List.replicate occurrences live).take arrived)) =
      some ((List.replicate occurrences opening).take arrived) := by
  dsimp
  rw [projected_replacement_preserves_normalized_identity _ _ _ _ roundTrip]
  simpa using replay_appendEdits ([] : List (Row (List (K × Value)))) _

example : ([(12349, 4)] : List (Nat × Nat)) ≠ normalizeEntries (fun key => key / 10 * 10) [(12349, 4)] := by decide
example : editEntry id 12349 (fun _ => none) [(12340, 1)] = [(12340, 1)] := by decide
example : editEntry (· / 10) 1234 (fun _ => none) [(12340, 1)] = [] := by decide
example : editEntry (· / 10) 1234 (fun _ => some 2) [(12340, 1)] = [(12340, 2)] := by decide

theorem normalized_list_insertion_matches_primary {Value : Type}
    (normalize : Value → Value) (before : List Value) (position : Nat) (incoming : Value) :
    (before.take position ++ [incoming] ++ before.drop position).map normalize =
      (before.map normalize).take position ++ [normalize incoming] ++ (before.map normalize).drop position := by
  simp

theorem normalized_append_preserves_all_occurrences {Value : Type}
    (normalize : Value → Value) (before appended : List Value) :
    (before ++ appended).map normalize = before.map normalize ++ appended.map normalize := by
  simp

example : ([12349, 12349] : List Nat) ≠ [12349, 12349].map (fun value => value / 10 * 10) := by decide

structure TaggedFields (Tag Field Value : Type) where
  active : Tag
  fields : List (Field × Value)
  deriving DecidableEq

def selectTaggedFields {Tag Field Value : Type} (selected : Tag → Field → Bool)
    (record : TaggedFields Tag Field Value) : TaggedFields Tag Field Value :=
  { record with fields := record.fields.filter (fun field => selected record.active field.1) }

/-- Each replacement installs the projected payload of its active case. -/
theorem typed_replacement_prefix_matches_primary {Tag Field Value : Type}
    (selected : Tag → Field → Bool) (before : TaggedFields Tag Field Value)
    (writes : List (TaggedFields Tag Field Value)) (arrived : Nat) :
    ((writes.take arrived).map (selectTaggedFields selected)).foldl (fun _ current => current)
        (selectTaggedFields selected before) =
      selectTaggedFields selected ((writes.take arrived).foldl (fun _ current => current) before) := by
  suffices ∀ (updates : List (TaggedFields Tag Field Value)) (initial : TaggedFields Tag Field Value),
      (updates.map (selectTaggedFields selected)).foldl (fun _ current => current)
          (selectTaggedFields selected initial) =
        selectTaggedFields selected (updates.foldl (fun _ current => current) initial) by
    exact this (writes.take arrived) before
  intro updates
  induction updates with
  | nil => intro initial; rfl
  | cons current updates ih =>
    intro initial
    simpa using ih current

example : selectTaggedFields (fun tag field => tag == (1 : Nat) && field == (1 : Nat))
    (⟨2, [(1, 7), (2, 8)]⟩ : TaggedFields Nat Nat Nat) = ⟨2, []⟩ := by decide

def decodeSelectedCase {Tag Field Value : Type} (selected : Tag → Field → Bool)
    (active : Tag) (markerRetained : Bool) (fields : List (Field × Value)) :
    Tag × Option (List (Field × Value)) :=
  (active, if markerRetained then some (fields.filter (fun field => selected active field.1)) else none)

theorem retained_case_marker_preserves_empty_payload {Tag Field Value : Type}
    (selected : Tag → Field → Bool) (active : Tag) (fields : List (Field × Value))
    (unselected : ∀ field ∈ fields, selected active field.1 = false) :
    decodeSelectedCase selected active true fields = (active, some []) := by
  have empty : fields.filter (fun field => selected active field.1) = [] :=
    List.filter_eq_nil_iff.mpr (by simpa using unselected)
  simp [decodeSelectedCase, empty]

example : decodeSelectedCase (fun _ _ : Nat => false) 2 false [(1, 7)] ≠
    decodeSelectedCase (fun _ _ : Nat => false) 2 true [(1, 7)] := by decide

def replaceEntryInAbsentMap {Key Value : Type} (outerExists : Bool) (key : Key) (value : Value) :
    Option (List (Key × Value)) :=
  if outerExists then some [(key, value)] else none

theorem absent_map_replay_matches_projected_primary {Key Qualifier Value : Type}
    (encode : Key → Qualifier) (select : Qualifier → Bool) (key : Key) (value : Value)
    (visible : select (encode key) = true) :
    replaceEntryInAbsentMap true key value = some (projectKeys encode select [(key, value)]) := by
  simp [replaceEntryInAbsentMap, projectKeys, visible]

theorem absent_outer_parent_rejects_replacement {Key Value : Type} (key : Key) (value : Value) :
    replaceEntryInAbsentMap false key value = none := rfl

theorem failed_normalization_preserves_validation_operand {Value : Type}
    (normalize : Value → Option Value) (validate : Value → Bool) (operand : Value)
    (unrepresentable : normalize operand = none) :
    validate ((normalize operand).getD operand) = validate operand := by
  simp [unrepresentable]

def projectMapPresence {Key Qualifier Value : Type} (encode : Key → Qualifier)
    (select : Qualifier → Bool) (entries : Option (List (Key × Value))) : Option (List (Key × Value)) :=
  entries.map (projectKeys encode select)

theorem hidden_entry_establishes_projected_map {Key Qualifier Value : Type}
    (encode : Key → Qualifier) (select : Qualifier → Bool) (key : Key) (value : Value)
    (hidden : select (encode key) = false) :
    projectMapPresence encode select (some [(key, value)]) = some [] ∧
      projectMapPresence encode select (none : Option (List (Key × Value))) ≠ some [] := by
  simp [projectMapPresence, projectKeys, hidden]

theorem hidden_entry_preserves_visible_siblings {Key Qualifier Value : Type}
    (encode : Key → Qualifier) (select : Qualifier → Bool) (prior : List (Key × Value))
    (key : Key) (value : Value) (hidden : select (encode key) = false) :
    projectMapPresence encode select (some (prior ++ [(key, value)])) =
      projectMapPresence encode select (some prior) := by
  simp [projectMapPresence, projectKeys, hidden]

/-- After a whole-map or ancestor reset, dropping a hidden recreation would
    leave the projected map absent. Replaying the exact post-write image keeps
    the map present with no selected entries, regardless of its old content. -/
theorem reset_then_hidden_recreation_preserves_presence {Key Qualifier Value : Type}
    (encode : Key → Qualifier) (select : Qualifier → Bool) (prior : List (Key × Value))
    (key : Key) (value : Value) (hidden : select (encode key) = false) :
    let before := projectMapPresence encode select (some prior)
    let final := projectMapPresence encode select (some [(key, value)])
    ([none, final].foldl (fun _ image => image) before = some []) ∧
      ([none].foldl (fun _ image => image) before ≠ final) := by
  simp [projectMapPresence, projectKeys, hidden]

end Maryk.ProjectedMapReplay
