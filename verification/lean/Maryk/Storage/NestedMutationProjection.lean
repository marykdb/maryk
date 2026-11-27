import Std

namespace Maryk.NestedMutationProjection

abbrev Route := List Nat

structure Child where
  route : Option Route
  privateField : Nat
  deriving DecidableEq

structure Children where
  visible : Option Child
  hidden : Option Child
  deriving DecidableEq

inductive Primary where
  | a (children : Option Children)
  | b (privateField : Nat)
  deriving DecidableEq

-- Each option distinguishes a missing map, child, or list from a present empty value.
abbrev SelectedChildren := Option (Option (Option Route))

inductive View where
  | a (children : SelectedChildren)
  | b
  deriving DecidableEq

def project : Primary → View
  | .a children => .a (children.map fun entries => entries.visible.map Child.route)
  | .b _ => .b

inductive ListEdit where
  | append (values : Route)
  | erase (value : Nat)
  | clearProperty

def editRoute (normalize : Nat → Nat) (edit : ListEdit) (route : Option Route) : Option Route :=
  match edit with
  | .append [] => route
  | .append values => some (route.getD [] ++ values.map normalize)
  | .erase value => route.map (·.erase (normalize value))
  | .clearProperty => none

/-- A raw in-memory list and its stored representation erase the same first occurrence. -/
theorem erase_matches_stored_order (normalize : Nat → Nat) (value : Nat) (raw : Route) :
    (raw.eraseP (fun item => normalize item == normalize value)).map normalize =
      (raw.map normalize).erase (normalize value) := by
  induction raw with
  | nil => rfl
  | cons item rest ih =>
    by_cases same : (normalize item == normalize value) = true
    · simp [List.erase_cons, same]
    · simp [same, ih]

inductive Mutation where
  | switchA (children : Option Children)
  | switchB (privateField : Nat)
  | putHidden (child : Child)
  | putVisible (child : Child)
  | editVisibleRoute (edit : ListEdit)

def emptyChildren : Children := ⟨none, none⟩

def mutate (normalize : Nat → Nat) (before : Primary) : Mutation → Option Primary
  | .switchA children => some (.a children)
  | .switchB value => some (.b value)
  | .putHidden child =>
    match before with
    | .a children => some (.a (some { children.getD emptyChildren with hidden := some child }))
    | .b _ => none
  | .putVisible child =>
    match before with
    | .a children => some (.a (some { children.getD emptyChildren with visible := some child }))
    | .b _ => none
  | .editVisibleRoute edit => do
    let .a (some children) := before | none
    let child ← children.visible
    pure (.a (some { children with
      visible := some { child with route := editRoute normalize edit child.route } }))

inductive Event where
  | replace (image : View)
  | putVisible (route : Option Route)
  | editVisibleRoute (edit : ListEdit)
  | skip

def replayLive (normalize : Nat → Nat) (view : View) : Event → Option View
  | .replace image => some image
  | .putVisible route =>
    match view with
    | .a _ => some (.a (some (some route)))
    | .b => none
  | .editVisibleRoute edit => do
    let .a (some (some route)) := view | none
    pure (.a (some (some (editRoute normalize edit route))))
  | .skip => some view

-- An omitted hidden child can have created its map. Read a complete selected image.
def liveEvent (after : Primary) : Mutation → Event
  | .switchA _ | .switchB _ | .putHidden _ => .replace (project after)
  | .putVisible child => .putVisible child.route
  | .editVisibleRoute edit => .editVisibleRoute edit

-- Logical markers recovered at a revision. A zero-length list still has a list marker.
inductive Stored where
  | aMapAbsent
  | aChildAbsent
  | aListAbsent
  | aList (values : Route)
  | b
  deriving DecidableEq

def retainedMarkers : Primary → Stored
  | .b _ => .b
  | .a none => .aMapAbsent
  | .a (some ⟨none, _⟩) => .aChildAbsent
  | .a (some ⟨some ⟨none, _⟩, _⟩) => .aListAbsent
  | .a (some ⟨some ⟨some values, _⟩, _⟩) => .aList values

def readHistory : Stored → View
  | .b => .b
  | .aMapAbsent => .a none
  | .aChildAbsent => .a (some none)
  | .aListAbsent => .a (some (some none))
  | .aList values => .a (some (some (some values)))

def hiddenHistoryEvent (before after : Stored) : Event :=
  match before, after with
  | .aMapAbsent, .aChildAbsent => .replace (.a (some none))
  | _, _ => .skip

theorem history_matches_primary (row : Primary) :
    readHistory (retainedMarkers row) = project row := by
  match row with
  | .b _ | .a none | .a (some ⟨none, _⟩) | .a (some ⟨some ⟨none, _⟩, _⟩) |
    .a (some ⟨some ⟨some _, _⟩, _⟩) => rfl

theorem hidden_history_step_matches_primary (normalize : Nat → Nat) (before after : Primary)
    (child : Child) (committed : mutate normalize before (.putHidden child) = some after) :
    replayLive normalize (project before) (hiddenHistoryEvent (retainedMarkers before) (retainedMarkers after)) =
      some (project after) := by
  cases before with
  | b _ => simp [mutate] at committed
  | a children =>
    simp only [mutate, Option.some.injEq] at committed
    subst after
    match children with
    | none | some ⟨none, _⟩ | some ⟨some ⟨none, _⟩, _⟩ | some ⟨some ⟨some _, _⟩, _⟩ => rfl

theorem live_step_matches_primary (normalize : Nat → Nat) (before after : Primary)
    (edit : Mutation) (committed : mutate normalize before edit = some after) :
    replayLive normalize (project before) (liveEvent after edit) = some (project after) := by
  cases edit with
  | switchA | switchB | putHidden => rfl
  | putVisible child =>
    cases before with
    | b _ => simp [mutate] at committed
    | a children =>
      simp only [mutate, Option.some.injEq] at committed
      subst after
      rfl
  | editVisibleRoute edit =>
    match before with
    | .b _ | .a none | .a (some ⟨none, _⟩) =>
      simp [mutate] at committed
    | .a (some ⟨some child, hidden⟩) =>
      change some (.a (some ⟨some { child with route := editRoute normalize edit child.route }, hidden⟩)) =
        some after at committed
      injection committed with committed
      subst after
      rfl

inductive Trace (normalize : Nat → Nat) : Primary → List (Mutation × Primary) → Prop where
  | nil (row : Primary) : Trace normalize row []
  | cons {before after edit rest} :
      mutate normalize before edit = some after →
      Trace normalize after rest →
      Trace normalize before ((edit, after) :: rest)

def replayTrace (normalize : Nat → Nat) (cache : View) :
    List (Mutation × Primary) → Option (List View)
  | [] => some []
  | (edit, after) :: rest => do
    let next ← replayLive normalize cache (liveEvent after edit)
    let suffix ← replayTrace normalize next rest
    pure (next :: suffix)

theorem every_replayed_revision_matches_history_and_primary
    (normalize : Nat → Nat) (start : Primary) (edits : List (Mutation × Primary))
    (trace : Trace normalize start edits) :
    replayTrace normalize (project start) edits =
      some (edits.map fun (_, row) => readHistory (retainedMarkers row)) := by
  induction trace with
  | nil => rfl
  | @cons before after edit rest committed _ ih =>
    simp [replayTrace, live_step_matches_primary normalize before after edit committed,
      history_matches_primary after, ih]

-- Filtering out a hidden child and its map creation leaves the view absent.
example :
    let before := Primary.a none
    let edit := Mutation.putHidden ⟨none, 1⟩
    let after := Primary.a (some ⟨none, some ⟨none, 1⟩⟩)
    mutate id before edit = some after ∧
    replayLive id (project before) .skip ≠ some (readHistory (retainedMarkers after)) ∧
    replayLive id (project before) (liveEvent after edit) = some (readHistory (retainedMarkers after)) := by
  decide

-- Deleting the last value retains the empty list. Deleting the property removes it.
example :
    readHistory (.aList (([4] : Route).erase 4)) ≠ readHistory .aListAbsent := by
  decide

-- The supplied point 41 has stored representation 4. One occurrence is removed.
example :
    let stored := [4, 9, 4]
    stored.erase 41 = [4, 9, 4] ∧
    editRoute (· / 10) (.erase 41) (some stored) = some [9, 4] := by
  decide

end Maryk.NestedMutationProjection
