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

inductive WorkingRoute where
  | unchanged
  | deleted
  | present (route : Route)

def readWorkingRoute (original : Option Route) : WorkingRoute → Option Route
  | .unchanged => original
  | .deleted => none
  | .present route => some route

def stageRoute (normalize : Nat → Nat) (original : Option Route)
    (working : WorkingRoute) (edit : ListEdit) : WorkingRoute :=
  match editRoute normalize edit (readWorkingRoute original working) with
  | none => .deleted
  | some route => .present route

theorem staged_route_matches_each_replayed_prefix (normalize : Nat → Nat)
    (original : Option Route) (working : WorkingRoute) (edits : List ListEdit) :
    readWorkingRoute original (edits.foldl (stageRoute normalize original) working) =
      edits.foldl (fun route edit => editRoute normalize edit route) (readWorkingRoute original working) := by
  induction edits generalizing working with
  | nil => rfl
  | cons edit remaining ih =>
    simp only [List.foldl_cons]
    rw [ih]
    unfold stageRoute
    cases editRoute normalize edit (readWorkingRoute original working) <;> rfl

-- Clearing a committed list removes its old values immediately for the next
-- edit in the same event, including when a removal from the absent list is a no-op.
example : readWorkingRoute (some [1, 2])
    ([ListEdit.clearProperty, .erase 1, .append [4, 4]].foldl
      (stageRoute id (some [1, 2])) .unchanged) = some [4, 4] := rfl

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

section FieldSelection

variable {Value Node Payload : Type}
variable (projectField : List (Nat × Node) → (Nat × Value) → (Nat × Node) → Payload)

-- Search for each stored item independently, keeping its index and consulting the full graph.
def selectFirstMatchingFields (graph nodes : List (Nat × Node)) (source : List (Nat × Value)) :
    List (Nat × Payload) :=
  source.filterMap fun item =>
    (nodes.find? fun node => node.1 == item.1).map fun node =>
      (item.1, projectField graph item node)

-- Each step advances the node cursor. `dropWhile` advances the stored-value cursor.
-- A descending node discards every provisional result and requests the fallback.
def mergeSelectedFields (graph : List (Nat × Node)) (previousIndex : Nat)
    (source : List (Nat × Value)) : List (Nat × Node) → Option (List (Nat × Payload))
  | [] => some []
  | node :: nodes =>
    if node.1 < previousIndex then none
    else
      let remaining := source.dropWhile fun item => decide (item.1 < node.1)
      match remaining with
      | [] => mergeSelectedFields graph node.1 [] nodes
      | item :: items =>
        if item.1 = node.1 then
          (mergeSelectedFields graph node.1 items nodes).map
            ((item.1, projectField graph item node) :: ·)
        else mergeSelectedFields graph node.1 remaining nodes

def copySelectingFields (graph : List (Nat × Node)) (source : List (Nat × Value)) :
    List (Nat × Payload) :=
  match source with
  | [] => []
  | _ :: _ =>
    match mergeSelectedFields projectField graph 0 source graph with
    | some projected => projected
    | none => selectFirstMatchingFields projectField graph graph source

private theorem selection_order_cons (previousIndex index : Nat) (indices : List Nat) :
    (previousIndex :: index :: indices).Pairwise (· ≤ ·) ↔
      previousIndex ≤ index ∧ (index :: indices).Pairwise (· ≤ ·) := by
  simp only [List.pairwise_cons, List.mem_cons, forall_eq_or_imp]
  constructor
  · rintro ⟨⟨bound, _⟩, ordered⟩
    exact ⟨bound, ordered⟩
  · rintro ⟨bound, ordered⟩
    exact ⟨⟨bound, fun i member => Nat.le_trans bound (ordered.1 i member)⟩, ordered⟩

private theorem selection_skips_lower_items (graph : List (Nat × Node))
    (node : Nat × Node) (nodes : List (Nat × Node)) (source : List (Nat × Value))
    (bound : ∀ next ∈ node :: nodes, node.1 ≤ next.1) :
    selectFirstMatchingFields projectField graph (node :: nodes)
        (source.dropWhile fun item => decide (item.1 < node.1)) =
      selectFirstMatchingFields projectField graph (node :: nodes) source := by
  induction source with
  | nil => rfl
  | cons item items ih =>
    by_cases lower : item.1 < node.1
    · have absent : ((node :: nodes).find? (fun next => next.1 == item.1)) = none := by
        apply List.find?_eq_none.mpr
        intro next member
        have ordered := bound next member
        simp only [beq_iff_eq]
        omega
      simpa [selectFirstMatchingFields, lower, absent] using ih
    · simp [lower]

private theorem selection_skips_nonmatching_node (graph : List (Nat × Node))
    (node : Nat × Node) (nodes : List (Nat × Node)) (source : List (Nat × Value))
    (absent : ∀ item ∈ source, node.1 ≠ item.1) :
    selectFirstMatchingFields projectField graph (node :: nodes) source =
      selectFirstMatchingFields projectField graph nodes source := by
  induction source with
  | nil => rfl
  | cons item items ih =>
    have headAbsent := absent item (by simp)
    have tailAbsent : ∀ other ∈ items, node.1 ≠ other.1 :=
      fun other member => absent other (by simp [member])
    have tailEqual := ih tailAbsent
    unfold selectFirstMatchingFields at tailEqual ⊢
    simp only [List.filterMap_cons, tailEqual]
    rw [List.find?_cons_of_neg (by simpa using headAbsent)]

/-- The cursor merge selects the same first node for every stored item, or rejects a descending graph. -/
theorem merge_selected_fields_matches_first_nodes (graph nodes : List (Nat × Node))
    (previousIndex : Nat) (source : List (Nat × Value))
    (storedOrder : source.Pairwise fun a b => a.1 < b.1) :
    mergeSelectedFields projectField graph previousIndex source nodes =
      if (previousIndex :: nodes.map Prod.fst).Pairwise (· ≤ ·)
      then some (selectFirstMatchingFields projectField graph nodes source) else none := by
  induction nodes generalizing previousIndex source with
  | nil =>
    have empty : selectFirstMatchingFields projectField graph [] source = [] := by
      simp [selectFirstMatchingFields]
    simp [mergeSelectedFields, empty]
  | cons node nodes ih =>
    simp only [mergeSelectedFields, List.map_cons, selection_order_cons]
    by_cases ascending : previousIndex ≤ node.1
    · simp only [ascending, true_and, Nat.not_lt.mpr ascending, ↓reduceIte]
      generalize suffix : source.dropWhile (fun item => decide (item.1 < node.1)) = remaining
      have remainingOrder : remaining.Pairwise fun a b => a.1 < b.1 :=
        suffix ▸ storedOrder.sublist (List.dropWhile_sublist _)
      have matchesRemaining :
          (if (node.1 :: nodes.map Prod.fst).Pairwise (· ≤ ·)
            then some (selectFirstMatchingFields projectField graph (node :: nodes) source) else none) =
          (if (node.1 :: nodes.map Prod.fst).Pairwise (· ≤ ·)
            then some (selectFirstMatchingFields projectField graph (node :: nodes) remaining) else none) := by
        split
        next nodesOrdered =>
          simp only [Option.some.injEq]
          rw [← suffix]
          symm
          apply selection_skips_lower_items
          intro next member
          rcases List.mem_cons.mp member with rfl | member
          · exact Nat.le_refl _
          · exact (List.pairwise_cons.mp nodesOrdered).1 _ (List.mem_map_of_mem member)
        next => rfl
      rw [matchesRemaining]
      cases remaining with
      | nil => simp [ih node.1 [] List.Pairwise.nil, selectFirstMatchingFields]
      | cons item items =>
        by_cases same : item.1 = node.1
        · have tailAbsent : ∀ other ∈ items, node.1 ≠ other.1 := by
            intro other member
            have greater := (List.pairwise_cons.mp remainingOrder).1 other member
            omega
          have keepsHead : selectFirstMatchingFields projectField graph (node :: nodes) (item :: items) =
              (item.1, projectField graph item node) :: selectFirstMatchingFields projectField graph nodes items := by
            rw [← selection_skips_nonmatching_node projectField graph node nodes items tailAbsent]
            simp [selectFirstMatchingFields, List.find?_cons, same]
          simp only [same, ↓reduceIte, ih node.1 items remainingOrder.tail, keepsHead]
          split <;> simp_all only [↓reduceIte, Option.map_some, Option.map_none]
        · have notLower := List.head?_dropWhile_not (fun item => decide (item.1 < node.1)) source
          rw [suffix] at notLower
          simp only [List.head?_cons, decide_eq_false_iff_not] at notLower
          have absent : ∀ other ∈ item :: items, node.1 ≠ other.1 := by
            intro other member
            rcases List.mem_cons.mp member with rfl | member
            · exact Ne.symm same
            have greater := (List.pairwise_cons.mp remainingOrder).1 other member
            omega
          simp only [same, ↓reduceIte, ih node.1 (item :: items) remainingOrder,
            selection_skips_nonmatching_node projectField graph node nodes _ absent]
    · simp only [ascending, false_and, Nat.lt_of_not_ge ascending, ↓reduceIte]

/-- Both the ordered merge and the unsorted fallback retain the first match in source order. -/
theorem copy_selecting_matches_first_nodes (graph : List (Nat × Node))
    (source : List (Nat × Value)) (storedOrder : source.Pairwise fun a b => a.1 < b.1) :
    copySelectingFields projectField graph source =
      selectFirstMatchingFields projectField graph graph source := by
  cases source with
  | nil => rfl
  | cons item items =>
    simp only [copySelectingFields, merge_selected_fields_matches_first_nodes _ _ _ _ _ storedOrder]
    by_cases ordered : (0 :: graph.map Prod.fst).Pairwise (· ≤ ·) <;> simp [ordered]

end FieldSelection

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
