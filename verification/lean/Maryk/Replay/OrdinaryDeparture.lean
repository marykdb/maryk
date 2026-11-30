import Std

namespace Maryk.OrdinaryDeparture

set_option autoImplicit false

abbrev Lifetime := Nat
abbrev Revision := Nat

structure Image where
  lifetime : Lifetime
  revision : Revision
  predicateHolds : Bool
  softDeleted : Bool
  deriving DecidableEq

inductive Mutation where
  | edit (predicateHolds : Bool)
  | hardDelete
  | softDelete
  | create (lifetime : Lifetime) (predicateHolds : Bool)
  deriving DecidableEq

structure Event where
  revision : Revision
  mutation : Mutation

inductive Departure where
  | filterExit (revision : Revision)
  | hardDelete (revision : Revision)
  | softDelete (revision : Revision)
  deriving DecidableEq

def visible (filterSoftDeleted : Bool) (image : Image) : Bool :=
  image.predicateHolds && !(filterSoftDeleted && image.softDeleted)

def applyEvent (primary : Option Image) (event : Event) : Option Image :=
  match event.mutation with
  | .edit predicateHolds => primary.map fun row => { row with revision := event.revision, predicateHolds }
  | .hardDelete => none
  | .softDelete => primary.map fun row => { row with revision := event.revision, softDeleted := true }
  | .create lifetime predicateHolds => some ⟨lifetime, event.revision, predicateHolds, false⟩

/-- A trace contains the primary transitions for one key, including transitions
which are invisible to the filter and incarnations after a hard deletion. -/
def primaryAfter (opening : Option Image) (trace : List Event) : Option Image :=
  trace.foldl applyEvent opening

def eventDeparture (filterSoftDeleted : Bool) (before : Image) (event : Event) :
    Option Departure :=
  if !visible filterSoftDeleted before ||
      ((applyEvent (some before) event).map (visible filterSoftDeleted)).getD false then none
  else
    match event.mutation with
    | .edit _ => some (.filterExit event.revision)
    | .hardDelete => some (.hardDelete event.revision)
    | .softDelete => some (.softDelete event.revision)
    | .create _ _ => none

/-- Deletion is source evidence. An ordinary edit needs an unfiltered image
whose revision and lifetime show that the failed predicate belongs to the edit. -/
def classify (filterSoftDeleted : Bool) (cached : Lifetime) (event : Event)
    (observation : Option Image) : Option Departure :=
  match event.mutation with
  | .hardDelete => some (.hardDelete event.revision)
  | .softDelete => if filterSoftDeleted then some (.softDelete event.revision) else none
  | .edit _ =>
      match observation with
      | some image =>
          if image.lifetime == cached && image.revision == event.revision &&
              !(filterSoftDeleted && image.softDeleted) && !image.predicateHolds
          then some (.filterExit event.revision)
          else none
      | none => none
  | .create _ _ => none

private theorem produced_image_revision (before : Option Image) (event : Event)
    (image : Image) (observed : applyEvent before event = some image) :
    image.revision = event.revision := by
  cases before <;> cases source : event.mutation <;> simp [applyEvent, source] at observed
  all_goals subst image; rfl

private theorem observation_at_event (after : Option Image) (later : List Event)
    (image : Image) (ordered : ∀ event ∈ later, image.revision < event.revision)
    (observed : primaryAfter after later = some image) : after = some image := by
  induction later generalizing after with
  | nil => exact observed
  | cons next rest ih =>
      have step := ih (applyEvent after next)
        (fun event member => ordered event (List.mem_cons_of_mem next member)) observed
      have revision := produced_image_revision after next image step
      exact False.elim ((Nat.ne_of_lt (ordered next (List.mem_cons_self))) revision)

/-- The known visible cached lifetime is the primary before the source event.
An asynchronous observation can follow any strictly later suffix for this key.
Any emitted departure is justified by the source event's primary transition. -/
theorem classified_departure_is_causal
    (filterSoftDeleted : Bool) (before : Image) (event : Event)
    (later : List Event) (departure : Departure)
    (cachedVisible : visible filterSoftDeleted before = true)
    (ordered : ∀ next ∈ later, event.revision < next.revision)
    (classified : classify filterSoftDeleted before.lifetime event
      (primaryAfter (applyEvent (some before) event) later) = some departure) :
    eventDeparture filterSoftDeleted before event = some departure := by
  cases source : event.mutation with
  | hardDelete =>
      simpa [eventDeparture, cachedVisible, applyEvent, source] using
        (show some (.hardDelete event.revision) = some departure by simpa [classify, source] using classified)
  | softDelete =>
      cases filterSoftDeleted <;>
        simp_all [classify, eventDeparture, applyEvent, visible]
  | create lifetime predicateHolds => simp [classify, source] at classified
  | edit predicateHolds =>
      cases observed : primaryAfter (applyEvent (some before) event) later with
      | none => simp [classify, source, observed] at classified
      | some image =>
          simp [classify, source, observed] at classified
          obtain ⟨⟨⟨_, revision⟩, _⟩, doesNotMatch⟩ := classified.1
          have stable := observation_at_event _ later image
            (fun next member => revision ▸ ordered next member) observed
          simp [applyEvent, source] at stable
          subst image
          change predicateHolds = false at doesNotMatch
          subst predicateHolds
          unfold eventDeparture
          rw [cachedVisible]
          simp [applyEvent, source, visible, ← classified.2]

/-- An edit cannot set the soft-delete flag. Within one revision and lifetime,
a deleted observation after an edit witnesses a later explicit deletion.
This trace admits only edits and soft deletions. -/
theorem same_revision_soft_deleted_requires_later_soft_delete
    (before observed : Image) (revision : Revision) (predicateHolds : Bool) (later : List Event)
    (active : before.softDeleted = false)
    (allowed : ∀ event ∈ later, event.revision = revision ∧
      (event.mutation = .softDelete ∨ ∃ holds, event.mutation = .edit holds))
    (observedAfter : primaryAfter (applyEvent (some before) ⟨revision, .edit predicateHolds⟩) later =
      some observed)
    (deleted : observed.softDeleted = true) :
    ∃ event ∈ later, event.revision = revision ∧ event.mutation = .softDelete := by
  induction later generalizing predicateHolds with
  | nil =>
      simp [primaryAfter, applyEvent] at observedAfter
      subst observed
      simp [active] at deleted
  | cons next rest ih =>
      obtain ⟨atRevision, source | ⟨holds, source⟩⟩ := allowed next List.mem_cons_self
      · exact ⟨next, List.mem_cons_self, atRevision, source⟩
      · have afterRest : primaryAfter (applyEvent (some before) ⟨revision, .edit holds⟩) rest =
            some observed := by
          simpa [primaryAfter, applyEvent, source, atRevision] using observedAfter
        obtain ⟨event, member, witness⟩ := ih holds
          (fun event member => allowed event (List.mem_cons_of_mem next member)) afterRest
        exact ⟨event, List.mem_cons_of_mem next member, witness⟩

/-- An edit-only batch can attribute a departure to its shared revision even
when the observed image cannot identify which particular edit caused it. -/
theorem same_revision_nonmatching_edit_batch_has_exit
    (filterSoftDeleted : Bool) (before observed : Image) (revision : Revision) (trace : List Event)
    (cachedVisible : visible filterSoftDeleted before = true)
    (edits : ∀ event ∈ trace, ∃ holds, event = ⟨revision, .edit holds⟩)
    (observedAfter : primaryAfter (some before) trace = some observed)
    (nonmatching : observed.predicateHolds = false) :
    ∃ (earlier : List Event) (event : Event) (later : List Event) (atExit : Image),
      trace = earlier ++ event :: later ∧ primaryAfter (some before) earlier = some atExit ∧
        eventDeparture filterSoftDeleted atExit event = some (.filterExit revision) := by
  induction trace generalizing before with
  | nil =>
      simp [primaryAfter] at observedAfter
      subst observed
      simp [visible, nonmatching] at cachedVisible
  | cons next rest ih =>
      obtain ⟨holds, rfl⟩ := edits next List.mem_cons_self
      cases holds with
      | false =>
          refine ⟨[], ⟨revision, .edit false⟩, rest, before, rfl, rfl, ?_⟩
          unfold eventDeparture
          rw [cachedVisible]
          simp [applyEvent, visible]
      | true =>
          let after := { before with revision := revision, predicateHolds := true }
          have stillVisible : visible filterSoftDeleted after = true := by
            simp [visible, after] at cachedVisible ⊢
            exact cachedVisible.2
          obtain ⟨earlier, event, later, atExit, split, image, exit⟩ := ih after stillVisible
            (fun event member => edits event (List.mem_cons_of_mem _ member)) observedAfter
          exact ⟨⟨revision, .edit true⟩ :: earlier, event, later, atExit,
            congrArg (⟨revision, .edit true⟩ :: ·) split, image, exit⟩

private def opening : Image := ⟨1, 10, true, false⟩
private def putMatching : Event := ⟨11, .edit true⟩
private def removeHard : Event := ⟨12, .hardDelete⟩
private def removeSoft : Event := ⟨12, .softDelete⟩
private def laterFilterExit : Event := ⟨12, .edit false⟩
private def reusedOutOfFilter : Event := ⟨13, .create 2 false⟩

theorem overtaken_edit_cannot_claim_later_departure :
    classify true 1 putMatching (primaryAfter (applyEvent (some opening) putMatching) [removeHard]) = none ∧
    classify true 1 putMatching (primaryAfter (applyEvent (some opening) putMatching) [removeSoft]) = none ∧
    classify true 1 putMatching
      (primaryAfter (applyEvent (some opening) putMatching) [laterFilterExit]) = none ∧
    classify true 1 putMatching (primaryAfter (applyEvent (some opening) putMatching)
      [removeHard, reusedOutOfFilter]) = none ∧
    classify true 1 removeHard (primaryAfter none [reusedOutOfFilter]) = some (.hardDelete 12) ∧
    classify true 1 removeSoft (applyEvent (some opening) removeSoft) = some (.softDelete 12) := by decide

/-- A real earlier exit followed by re-entry does not turn a deleted final
image into filter-exit evidence for an edit at the shared revision. -/
theorem same_revision_exit_reentry_then_soft_delete :
    let exit : Event := ⟨11, .edit false⟩
    let reenter : Event := ⟨11, .edit true⟩
    let soft : Event := ⟨11, .softDelete⟩
    eventDeparture true opening exit = some (.filterExit 11) ∧
      (primaryAfter (some opening) [exit, reenter]).any (visible true) = true ∧
      primaryAfter (some opening) [exit, reenter, soft] = some ⟨1, 11, true, true⟩ ∧
      classify true 1 exit (primaryAfter (some opening) [exit, reenter, soft]) = none ∧
      classify true 1 reenter (primaryAfter (some opening) [exit, reenter, soft]) = none ∧
      classify true 1 soft (primaryAfter (some opening) [exit, reenter, soft]) = some (.softDelete 11) := by
  decide

/-- At a strictly newer deletion revision, a matching record outranks every
previous candidate when deleted rows are included, and is excluded otherwise. -/
theorem soft_delete_can_enter_newest_window
    (old : Image) (previous : List Image) (revision : Revision)
    (qualifies : old.predicateHolds = true)
    (newest : ∀ row ∈ previous, row.revision < revision) :
    ∃ current, applyEvent (some old) ⟨revision, .softDelete⟩ = some current ∧
      current.lifetime = old.lifetime ∧ visible false current = true ∧ visible true current = false ∧
      (∀ row ∈ previous, row.revision < current.revision) := by
  exact ⟨{ old with revision, softDeleted := true }, rfl, rfl,
    by simp [visible, qualifies], by simp [visible], newest⟩

example :
    classify true 1 ⟨11, .edit false⟩ (applyEvent (some opening) ⟨11, .edit false⟩) =
      some (.filterExit 11) := by decide

end Maryk.OrdinaryDeparture
