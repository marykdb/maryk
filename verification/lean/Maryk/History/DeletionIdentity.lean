import Maryk.Replay.OrderedCatchUp

namespace Maryk.DeletionIdentity

open OrderedCatchUp

set_option autoImplicit false

structure Deletion where
  key : Key
  lifetime : Lifetime
  revision : Revision
  deriving DecidableEq, Repr

def removes {Payload : Type} (deleted : Deletion) (row : Row Payload) : Bool :=
  decide (row.key = deleted.key ∧ row.lifetime = deleted.lifetime ∧ row.revision ≤ deleted.revision)

def applyDeletion {Payload : Type} (deleted : Deletion) (cache : List (Row Payload)) :
    List (Row Payload) :=
  cache.filter fun row => !removes deleted row

theorem keeps_replacement {Payload : Type} (deleted : Deletion) (cache : List (Row Payload))
    (row : Row Payload) (present : row ∈ cache) (differentLifetime : row.lifetime ≠ deleted.lifetime) :
    row ∈ applyDeletion deleted cache := by
  simpa [applyDeletion, removes, differentLifetime] using present

theorem deletion_removes_all_occurrences {Payload : Type} (deleted : Deletion)
    (cache : List (Row Payload)) (row : Row Payload)
    (sameKey : row.key = deleted.key) (sameLifetime : row.lifetime = deleted.lifetime)
    (oldEnough : row.revision ≤ deleted.revision) : row ∉ applyDeletion deleted cache := by
  simp [applyDeletion, removes, sameKey, sameLifetime, oldEnough]

/-- The current removal wire format carries key and revision. It can reject
    old deletions when the replacement's creation revision is strictly later. -/
def removesByRevision {Payload : Type} (key : Key) (revision createdAt : Revision)
    (row : Row Payload) : Bool :=
  decide (row.key = key ∧ createdAt ≤ revision)

theorem preserves_later_creation {Payload : Type} (key : Key) (revision createdAt : Revision)
    (row : Row Payload) (bornLater : revision < createdAt) :
    removesByRevision key revision createdAt row = false := by
  simp [removesByRevision, Nat.not_le_of_gt bornLater]

inductive WireRecordEdit
  | addition (createdAt : Revision)
  | change (revision : Revision)
  | deletion (revision : Revision)
  | membershipRemoval

def WireRecordEdit.recordRevision : WireRecordEdit → Option Revision
  | .addition birth | .change birth | .deletion birth => some birth
  | .membershipRemoval => none

/-- Guard the cached occurrence before applying an edit, including before
    using an insertion or movement index from the event. -/
def guardWireEdit {RowT : Type} (birth : Revision) (edit : WireRecordEdit)
    (apply : List RowT → Option (List RowT)) (cache : List RowT) : Option (List RowT) :=
  if (edit.recordRevision.map (fun revision => decide (revision < birth))).getD false then some cache
  else apply cache

def replayWireEdits {RowT : Type} (birth : Revision)
    (apply : WireRecordEdit → List RowT → Option (List RowT)) (cache : List RowT) :
    List WireRecordEdit → Option (List RowT)
  | [] => some cache
  | edit :: rest =>
    (guardWireEdit birth edit (apply edit) cache).bind fun next =>
      replayWireEdits birth apply next rest

theorem previous_lifetime_edit_preserves_cache {RowT : Type} (birth revision : Revision)
    (edit : WireRecordEdit) (cache : List RowT) (apply : List RowT → Option (List RowT))
    (record : edit.recordRevision = some revision) (earlier : revision < birth) :
    guardWireEdit birth edit apply cache = some cache := by
  simp [guardWireEdit, record, earlier]

theorem revision_at_or_after_creation_applies_edit {RowT : Type} (birth revision : Revision)
    (edit : WireRecordEdit) (cache : List RowT) (apply : List RowT → Option (List RowT))
    (record : edit.recordRevision = some revision) (current : birth ≤ revision) :
    guardWireEdit birth edit apply cache = apply cache := by
  simp [guardWireEdit, record, Nat.not_lt_of_ge current]

theorem membership_removal_uses_view_semantics {RowT : Type} (birth : Revision)
    (cache : List RowT) (apply : List RowT → Option (List RowT)) :
    guardWireEdit birth .membershipRemoval apply cache = apply cache := rfl

private theorem older_wire_events_preserve_cache {RowT : Type} (birth : Revision)
    (apply : WireRecordEdit → List RowT → Option (List RowT)) (cache : List RowT)
    (events : List WireRecordEdit)
    (old : ∀ event ∈ events, ∃ revision, event.recordRevision = some revision ∧ revision < birth) :
    replayWireEdits birth apply cache events = some cache := by
  induction events with
  | nil => rfl
  | cons head rest ih =>
    obtain ⟨revision, record, earlier⟩ := old head (by simp)
    have headPreserves := previous_lifetime_edit_preserves_cache birth revision head cache
      (apply head) record earlier
    rw [replayWireEdits, headPreserves]
    exact ih fun event member => old event (List.mem_cons_of_mem _ member)

theorem older_lifetime_events_preserve_every_prefix {RowT : Type} (birth : Revision)
    (apply : WireRecordEdit → List RowT → Option (List RowT)) (cache : List RowT)
    (events : List WireRecordEdit) (prefixLength : Nat)
    (old : ∀ event ∈ events, ∃ revision, event.recordRevision = some revision ∧ revision < birth) :
    replayWireEdits birth apply cache (events.take prefixLength) = some cache := by
  exact older_wire_events_preserve_cache birth apply cache (events.take prefixLength)
    (fun event member => old event (List.mem_of_mem_take member))

inductive LegacyRowEvent (RowT : Type)
  | patch (edit : RowT → RowT)
  | retire
  | snapshot (row : RowT)

def applyLegacyRowEvent {RowT : Type} (previous : Option RowT) :
    LegacyRowEvent RowT → Option RowT
  | .patch edit => previous.map edit
  | .retire => none
  | .snapshot row => some row

theorem legacy_patches_without_base_leave_row_missing {RowT : Type}
    (patches : List (RowT → RowT)) :
    (patches.map LegacyRowEvent.patch).foldl applyLegacyRowEvent none = none := by
  induction patches with
  | nil => rfl
  | cons patch rest ih => simpa [applyLegacyRowEvent] using ih

theorem legacy_replacement_absorbs_uncached_lifetime {RowT : Type}
    (patches : List (RowT → RowT)) (replacement : RowT) (later : List (LegacyRowEvent RowT)) :
    List.foldl applyLegacyRowEvent none
        (patches.map LegacyRowEvent.patch ++ [LegacyRowEvent.retire, LegacyRowEvent.snapshot replacement] ++ later) =
      later.foldl applyLegacyRowEvent (some replacement) := by
  simp [List.foldl_append, applyLegacyRowEvent, legacy_patches_without_base_leave_row_missing]

/-- The complete cache supplied by the caller fixes the overlap boundary for replay. -/
def replayPatches {Payload : Type} (creation baselineCreation covered : Revision)
    (initial : Payload) (patches : List (Revision × (Payload → Payload))) : Payload :=
  patches.foldl (fun value (revision, edit) =>
    if creation = baselineCreation ∧ revision ≤ covered then value else edit value) initial

theorem covered_patches_preserve_every_prefix {Payload : Type}
    (creation covered : Revision) (initial : Payload)
    (patches : List (Revision × (Payload → Payload))) (count : Nat)
    (included : ∀ patch ∈ patches, patch.1 ≤ covered) :
    replayPatches creation creation covered initial (patches.take count) = initial := by
  have replayCovered : ∀ events : List (Revision × (Payload → Payload)),
      (∀ patch ∈ events, patch.1 ≤ covered) →
      replayPatches creation creation covered initial events = initial := by
    intro events
    induction events with
    | nil => simp [replayPatches]
    | cons head rest ih =>
      intro allCovered
      have headCovered := allCovered head (by simp)
      simpa [replayPatches, headCovered] using ih
        (fun event member => allCovered event (List.mem_cons_of_mem _ member))
  exact replayCovered _ (fun event member => included event (List.mem_of_mem_take member))

theorem newer_tied_patches_both_apply {Payload : Type}
    (creation baselineCreation covered revision : Revision) (initial : Payload)
    (first second : Payload → Payload) (newer : covered < revision) :
    replayPatches creation baselineCreation covered initial [(revision, first), (revision, second)] =
      second (first initial) := by
  simp [replayPatches, Nat.not_le_of_lt newer]

theorem other_lifetime_does_not_share_coverage {Payload : Type}
    (creation baselineCreation covered revision : Revision) (initial : Payload)
    (edit : Payload → Payload) (different : creation ≠ baselineCreation) :
    replayPatches creation baselineCreation covered initial [(revision, edit)] = edit initial := by
  simp [replayPatches, different]

def preferNewerImage {Payload : Type} (current incoming : Revision × Revision × Payload) :
    Revision × Revision × Payload :=
  if current.1 = incoming.1 ∧ incoming.2.1 < current.2.1 then current else incoming

theorem earlier_snapshot_cannot_regress_complete_cache {Payload : Type}
    (creation earlier later : Revision) (cached incoming : Payload) (older : earlier < later) :
    preferNewerImage (creation, later, cached) (creation, earlier, incoming) = (creation, later, cached) := by
  simp [preferNewerImage, older]

example : [(3, fun xs : List Nat => xs ++ [1]), (5, fun xs => xs ++ [2]), (5, fun xs => xs ++ [3])].foldl
    (fun value event => event.2 value) [0, 1] = [0, 1, 1, 2, 3] := by decide

example : replayPatches 1 1 3 [0, 1] [(3, (· ++ [1])), (5, (· ++ [2])), (5, (· ++ [3]))] =
    [0, 1, 2, 3] := by decide

/-- A live producer tracks creation separately from a retained cutoff for
    deltas already included by a complete follow-up read. -/
structure ListenerRowRevision where
  creation : Revision
  coveredThrough : Option Revision

def ListenerRowRevision.ignores (row : ListenerRowRevision) (event : Revision) : Bool :=
  decide (event < row.creation) ||
    (row.coveredThrough.map fun covered => decide (event ≤ covered)).getD false

private def releaseCoverage (row : ListenerRowRevision) (event : Revision) :
    ListenerRowRevision :=
  match row.coveredThrough with
  | some covered => if covered < event then { row with coveredThrough := none } else row
  | none => row

theorem retired_notice_is_ignored (row : ListenerRowRevision) (retired : Revision)
    (old : retired < row.creation) : row.ignores retired = true := by
  simp [ListenerRowRevision.ignores, old]

def deliverUncovered (row : ListenerRowRevision) (events : List Revision) : List Revision :=
  events.filter (fun event => !row.ignores event)

theorem delayed_covered_notice_is_ignored (row : ListenerRowRevision)
    (covered delayed : Revision) (boundary : row.coveredThrough = some covered)
    (withinSnapshot : delayed ≤ covered) (first rest : List Revision) :
    deliverUncovered row (first ++ delayed :: rest) = deliverUncovered row (first ++ rest) := by
  have ignore : row.ignores delayed = true := by
    simp [ListenerRowRevision.ignores, boundary, withinSnapshot]
  simp [deliverUncovered, ignore]

theorem newer_notice_remains_deliverable (row : ListenerRowRevision) (covered event : Revision)
    (boundary : row.coveredThrough = some covered)
    (sameLifetime : row.creation ≤ event) (later : covered < event) :
    row.ignores event = false := by
  simp [ListenerRowRevision.ignores, boundary, Nat.not_lt_of_ge sameLifetime, Nat.not_le_of_gt later]

-- The old release admitted a same-lifetime append after a later event.
example : (releaseCoverage ⟨5, some 8⟩ 9).ignores 7 = false := by decide
example : deliverUncovered ⟨5, some 8⟩ [9, 7, 10] = [9, 10] := by decide

/-- The slot is computed after retiring the old identity. The selected
    snapshot can be a replacement for that key or another eligible row. -/
def installReadAheadSlot {Payload : Type} (retired : Key) (cache : List (Row Payload))
    (position : Nat) (selected : Row Payload) : Option (List (Row Payload)) :=
  applyEdit (cache.filter (fun row => row.key != retired)) (.insert position selected)

theorem read_ahead_removal_and_insertion_reconstruct {Payload : Type}
    (retired : Key) (cache left right : List (Row Payload)) (selected : Row Payload)
    (remaining : cache.filter (fun row => row.key != retired) = left ++ right) :
    installReadAheadSlot retired cache left.length selected = some (left ++ selected :: right) := by
  simp [installReadAheadSlot, remaining, applyEdit]

theorem read_ahead_snapshot_absorbs_its_queued_delta (creation lastRevision event : Revision)
    (covered : event ≤ lastRevision) :
    ListenerRowRevision.ignores ⟨creation, some lastRevision⟩ event = true := by
  simp [ListenerRowRevision.ignores, covered]

theorem read_ahead_reconstructs_primary_window {Primary Payload : Type}
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (order : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (retired : Key) (cached left right : List (Row Payload)) (selected : Row Payload)
    (remaining : cached.filter (fun row => row.key != retired) = left ++ right)
    (atSnapshot : scan primary accepts order limit project = left ++ selected :: right) :
    installReadAheadSlot retired cached left.length selected =
      some (scan primary accepts order limit project) := by
  rw [atSnapshot]
  exact read_ahead_removal_and_insertion_reconstruct retired cached left right selected remaining

/-- State restore publishes the record revision separately from creation. -/
def restoredAddition {Payload : Type} (row : Row Payload) (creation : Option Lifetime) : Row Payload :=
  { row with lifetime := creation.getD row.revision }

theorem restored_addition_keeps_creation_and_record_revision {Payload : Type} (primary : Row Payload) :
    restoredAddition primary (some primary.lifetime) = primary := by
  cases primary
  rfl

theorem absent_creation_metadata_uses_record_revision {Payload : Type} (row : Row Payload) :
    (restoredAddition row none).lifetime = row.revision := rfl

example : restoredAddition (⟨1, 8, 10, [0]⟩ : Row (List Nat)) none ≠ ⟨1, 8, 10, [0]⟩ := by decide

def selectLiveRefill {Payload : Type} (cache window : List (Row Payload)) : Option (Row Payload) :=
  window.find? fun row => !(cache.map Row.key).contains row.key

theorem live_refill_reconstructs_primary_window {Primary Payload : Type}
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (order : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (left right : List (Row Payload)) (entering : Row Payload)
    (unseen : entering.key ∉ (left ++ right).map Row.key)
    (atSnapshot : scan primary accepts order limit project = left ++ entering :: right) :
    let target := scan primary accepts order limit project
    (selectLiveRefill (left ++ right) target).bind
      (fun row => applyEdit (left ++ right) (.insert left.length row)) = some target := by
  have selected : selectLiveRefill (left ++ right) (left ++ entering :: right) = some entering := by
    apply List.find?_eq_some_iff_append.mpr
    refine ⟨by simpa using unseen, left, right, rfl, ?_⟩
    intro row member
    simp
    exact Or.inl ⟨row, member, rfl⟩
  simp [atSnapshot, selected, applyEdit]

theorem primary_refill_respects_opening_boundary {Primary Payload : Type}
    (primary : List (Row Primary)) (inside : Key → Bool) (accepts : Row Primary → Bool)
    (order : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (cache : List (Row Payload)) (row : Row Payload)
    (found : selectLiveRefill cache
      (scan primary (fun source => inside source.key && accepts source) order limit project) =
      some row) :
    inside row.key = true := by
  have member : row ∈
      scan primary (fun source => inside source.key && accepts source) order limit project :=
    List.mem_of_find?_eq_some found
  unfold scan at member
  obtain ⟨source, survives, rfl⟩ := List.mem_map.mp member
  have available := List.mem_filter.mp (List.mem_mergeSort.mp (List.mem_of_mem_take survives))
  exact (Bool.and_eq_true_iff.mp available.2).1

private def survivingRow : Row Nat := ⟨2, 1, 10, 2⟩
private def enteringRow : Row Nat := ⟨3, 1, 11, 3⟩

example : selectLiveRefill [survivingRow] [survivingRow] = none := by decide
example : selectLiveRefill [survivingRow] [survivingRow, enteringRow] = some enteringRow := by decide

private def earlierRefill : Row Nat := ⟨1, 1, 12, 1⟩
private def byPrimaryKey (left right : Row Nat) : Bool := decide (left.key ≤ right.key)

example : selectLiveRefill [survivingRow]
    (scan [survivingRow, enteringRow, earlierRefill]
      (fun row => decide (survivingRow.key < row.key)) byPrimaryKey 1 id) = some enteringRow ∧
    selectLiveRefill [survivingRow]
      (scan [survivingRow, enteringRow, earlierRefill] (fun _ => true) byPrimaryKey 2 id) =
      some earlierRefill := by
  constructor <;> cbv

/-- For a query that includes soft-deleted records, a deletion notice is a
    change to the deletion flag. A newer primary image supersedes that delta. -/
def includedSoftDeleteImage {Payload : Type} (notice : Revision)
    (cached observed : Row (Bool × Payload)) : Row (Bool × Payload) :=
  if notice < observed.revision then observed else
    { cached with revision := notice, payload := (true, cached.payload.2) }

theorem soft_delete_read_ahead_keeps_primary_status {Payload : Type}
    (notice : Revision) (cached observed : Row (Bool × Payload))
    (ahead : notice < observed.revision) : includedSoftDeleteImage notice cached observed = observed := by
  simp [includedSoftDeleteImage, ahead]

theorem soft_delete_read_ahead_reconstructs_window {Primary Payload : Type}
    (primary : List (Row Primary)) (order : Row Primary → Row Primary → Bool)
    (visible : Row Primary → Bool) (limit : Nat) (project : Primary → Bool × Payload)
    (notice : Revision) (cached observed : Row (Bool × Payload))
    (cache left right : List (Row (Bool × Payload)))
    (ahead : notice < observed.revision)
    (remaining : cache.filter (fun row => row.key != cached.key) = left ++ right)
    (atSnapshot : scan primary visible order limit project = left ++ observed :: right) :
    installReadAheadSlot cached.key cache left.length (includedSoftDeleteImage notice cached observed) =
      some (scan primary visible order limit project) := by
  rw [soft_delete_read_ahead_keeps_primary_status notice cached observed ahead]
  exact read_ahead_reconstructs_primary_window primary visible order limit project
    cached.key cache left right observed remaining atSnapshot

example : includedSoftDeleteImage 2 (⟨2, 1, 1, (false, [0])⟩ : Row (Bool × List Nat))
    ⟨2, 1, 3, (false, [0, 1])⟩ ≠ ⟨2, 1, 2, (true, [0])⟩ := by decide

private def rankOrder (a b : Row Nat) : Bool := decide (a.payload ≤ b.payload)
private def anchor : Row Nat := ⟨1, 1, 1, 2⟩
private def priorEdit : Row Nat := ⟨2, 1, 2, 9⟩
private def laterImage : Row Nat := ⟨2, 1, 3, 0⟩

-- Using the latest rank to position the earlier payload misorders the cache.
example : some [priorEdit, anchor] ≠
    installReadAheadSlot 2 [anchor, ⟨2, 1, 1, 3⟩] 0 laterImage := by decide
example : installReadAheadSlot 2 [anchor, ⟨2, 1, 1, 3⟩] 0 laterImage =
    some (scan [anchor, laterImage] (fun _ => true) rankOrder 2 id) := by
  simp [scan, rankOrder, anchor, laterImage, installReadAheadSlot, applyEdit]

def replaceOnLaterCreation {Payload : Type} (cachedCreation announcedCreation : Revision)
    (retired : Key) (cache : List (Row Payload)) (position : Nat) (selected : Row Payload) :
    Option (List (Row Payload)) :=
  if cachedCreation < announcedCreation then installReadAheadSlot retired cache position selected
  else some cache

theorem repeated_creation_leaves_cache {Payload : Type} (creation : Revision) (key : Key)
    (cache : List (Row Payload)) (position : Nat) (snapshot : Row Payload) :
    replaceOnLaterCreation creation creation key cache position snapshot = some cache := by
  simp [replaceOnLaterCreation]

/-- A prior departure changes whether the notification payload can establish
    membership. The point read already applies the request's visibility. -/
def additionImage {Payload : Type} (departed : Bool) (announced : Row Payload)
    (primary : Option (Row Payload)) : Option (Row Payload) :=
  if departed then primary else some announced

theorem delayed_addition_cannot_resurrect_departed_key {Payload : Type}
    (announced : Row Payload) : additionImage true announced none = none := by
  rfl

theorem reentry_uses_primary_lifetime {Payload : Type} (announced current : Row Payload) :
    additionImage true announced (some current) = some current := by
  rfl

def needsAdditionRead (tracked : Option (List Key)) (key : Key) : Bool :=
  tracked.elim true (fun keys => decide (key ∈ keys))

theorem discarding_departure_set_never_skips_required_lookup (tracked : List Key) (key : Key)
    (_ : needsAdditionRead (some tracked) key = true) :
    needsAdditionRead none key = true := by
  rfl

example : additionImage false (⟨1, 1, 1, "retired"⟩ : Row String) none ≠ none := by decide

theorem later_creation_retires_old_occurrences {Payload : Type} (cached announced : Revision)
    (later : cached < announced) (key : Key) (cache left right : List (Row Payload))
    (selected : Row Payload)
    (remaining : cache.filter (fun row => row.key != key) = left ++ right) :
    replaceOnLaterCreation cached announced key cache left.length selected = some (left ++ selected :: right) := by
  simp [replaceOnLaterCreation, later, read_ahead_removal_and_insertion_reconstruct key cache left right selected remaining]

-- An insertion before the earlier tombstone cannot retire the already cached row.
example : (applyEdit ([⟨1, 1, 1, "old"⟩] : List (Row String)) (.insert 0 ⟨1, 2, 2, "new"⟩)).map
    (List.map Row.key) = some [1, 1] := by decide

/-- A retained deletion in the requested resume window can clear a matching
    cached row whose creation was already covered by the caller's checkpoint. -/
theorem deletion_in_resume_window_clears_cached_key {Payload : Type} (key : Key)
    (revision createdAt fromRevision : Revision) (row : Row Payload)
    (declaredBeforeResume : createdAt < fromRevision)
    (deletionInWindow : fromRevision ≤ revision) :
    removesByRevision key revision createdAt row = decide (row.key = key) := by
  have creationBeforeDeletion := Nat.le_trans (Nat.le_of_lt declaredBeforeResume) deletionInWindow
  simp [removesByRevision, creationBeforeDeletion]

/-- If two lifetime-qualified deletions share a wire identity, a consumer
    holding a row from one of those lifetimes cannot distinguish them. -/
theorem equal_revision_wire_collision {Payload : Type} (row : Row Payload)
    (retired active : Deletion)
    (sameKey : retired.key = active.key) (sameRevision : retired.revision = active.revision)
    (keepsRow : removes retired row = false) (removesRow : removes active row = true) :
    ¬ ∃ decode : Key → Revision → Row Payload → Bool,
      decode retired.key retired.revision row = removes retired row ∧
      decode active.key active.revision row = removes active row := by
  rintro ⟨decode, before, after⟩
  rw [sameKey, sameRevision, keepsRow] at before
  rw [removesRow, before] at after
  contradiction

/-- Point tombstones and the durable history of deletions have independent lifecycles. -/
structure Evidence where
  point : Option Deletion
  history : List Deletion

def inWindow (key : Key) (fromRevision upper : Revision) (deleted : Deletion) : Bool :=
  decide (deleted.key = key ∧ fromRevision ≤ deleted.revision ∧ deleted.revision ≤ upper)

def findDeletion (evidence : Evidence) (key : Key) (fromRevision upper : Revision) : Option Deletion :=
  match evidence.point.filter (inWindow key fromRevision upper) with
  | some deleted => some deleted
  | none => evidence.history.find? (inWindow key fromRevision upper)

/-- Removing a point marker leaves the bounded lookup unchanged if history
    independently returns the same event for that request. -/
theorem retains_evidence_after_compaction (evidence : Evidence)
    (key : Key) (fromRevision upper : Revision)
    (covered : ∀ deleted, evidence.point.filter (inWindow key fromRevision upper) = some deleted →
      evidence.history.find? (inWindow key fromRevision upper) = some deleted) :
    findDeletion { evidence with point := none } key fromRevision upper =
      findDeletion evidence key fromRevision upper := by
  unfold findDeletion
  cases h : evidence.point.filter (inWindow key fromRevision upper) with
  | none => rfl
  | some deleted => exact covered deleted h

inductive RetainedHistory
  | indexed (deletions : List Deletion)
  | pending (deletions : List Deletion)
  | unavailable

def RetainedHistory.deletions : RetainedHistory → List Deletion
  | .indexed deletions | .pending deletions => deletions
  | .unavailable => []

def resolveDeletion (point : Option Deletion) (source : RetainedHistory)
    (key : Key) (fromRevision upper : Revision) : Option Deletion :=
  findDeletion ⟨point, source.deletions⟩ key fromRevision upper

theorem retained_lookup_returns_latest (history : List Deletion)
    (newestFirst : history.Pairwise (fun earlier later => later.revision ≤ earlier.revision))
    (key : Key) (fromRevision upper : Revision) (found : Deletion)
    (lookup : resolveDeletion none (.pending history) key fromRevision upper = some found)
    (candidate : Deletion) (member : candidate ∈ history)
    (inBounds : inWindow key fromRevision upper candidate = true) :
    candidate.revision ≤ found.revision := by
  induction history with
  | nil => simp at member
  | cons first rest ih =>
    obtain ⟨latest, orderedRest⟩ := List.pairwise_cons.mp newestFirst
    by_cases headInBounds : inWindow key fromRevision upper first = true
    · have same : first = found := by
        simpa [resolveDeletion, RetainedHistory.deletions, findDeletion, headInBounds] using lookup
      subst found
      rcases List.mem_cons.mp member with rfl | inRest
      · exact Nat.le_refl _
      · exact latest candidate inRest
    · have remaining : candidate ∈ rest := by
        rcases List.mem_cons.mp member with same | inRest
        · subst candidate
          exact False.elim (headInBounds inBounds)
        · exact inRest
      have restLookup : resolveDeletion none (.pending rest) key fromRevision upper = some found := by
        simpa [resolveDeletion, RetainedHistory.deletions, findDeletion, headInBounds] using lookup
      exact ih orderedRest restLookup remaining

theorem publishing_pending_history_preserves_lookup (point : Option Deletion)
    (history : List Deletion) (key : Key) (fromRevision upper : Revision) :
    resolveDeletion point (.pending history) key fromRevision upper =
      resolveDeletion point (.indexed history) key fromRevision upper := rfl

/-- When the point marker is the newest deletion for this key, the ordered
    per-key history can keep it first before the point marker is discarded. -/
theorem retaining_point_before_clear_preserves_lookups (point : Deletion)
    (olderDeletions : List Deletion) (key : Key) (fromRevision upper : Revision) :
    resolveDeletion none (.pending (point :: olderDeletions)) key fromRevision upper =
      resolveDeletion (some point) (.pending olderDeletions) key fromRevision upper := by
  cases qualifies : inWindow key fromRevision upper point <;>
    simp [resolveDeletion, RetainedHistory.deletions, findDeletion, Option.filter, qualifies]

def newerRevision : Option Revision → Option Revision → Option Revision
  | none, right => right
  | left, none => left
  | some left, some right => some (max left right)

theorem newerRevision_assoc (a b c : Option Revision) :
    newerRevision (newerRevision a b) c = newerRevision a (newerRevision b c) := by
  cases a <;> cases b <;> cases c <;> simp [newerRevision, Nat.max_assoc]

def newestInWindow (key : Key) (fromRevision upper : Revision) : List Deletion → Option Revision
  | [] => none
  | deletion :: rest => newerRevision
      (if inWindow key fromRevision upper deletion then some deletion.revision else none)
      (newestInWindow key fromRevision upper rest)

/-- The newest bounded deletion is unchanged when the evidence is split
    between a previously populated index and newly written pending markers. -/
theorem split_history_uses_newest (key : Key) (fromRevision upper : Revision)
    (indexed pending : List Deletion) :
    newestInWindow key fromRevision upper (indexed ++ pending) =
      newerRevision (newestInWindow key fromRevision upper indexed)
        (newestInWindow key fromRevision upper pending) := by
  induction indexed with
  | nil => rfl
  | cons head tail ih =>
    simp only [List.cons_append, newestInWindow, ih, newerRevision_assoc]

theorem newest_window_at_most (history : List Deletion) (key : Key) (lower upper bound : Revision)
    (eligible : ∀ deletion ∈ history, inWindow key lower upper deletion = true →
      deletion.revision ≤ bound) :
    (newestInWindow key lower upper history).all (fun revision => decide (revision ≤ bound)) =
      true := by
  induction history with
  | nil => rfl
  | cons deletion rest ih =>
    have tail := ih fun row member => eligible row (List.mem_cons_of_mem _ member)
    by_cases inBounds : inWindow key lower upper deletion = true
    · have first := eligible deletion (by simp) inBounds
      cases result : newestInWindow key lower upper rest with
      | none => simp [newestInWindow, inBounds, result, newerRevision, Option.all, first]
      | some revision =>
        have below : revision ≤ bound := by simpa [result, Option.all] using tail
        simpa [newestInWindow, inBounds, result, newerRevision, Option.all] using
          (Nat.max_le.mpr ⟨first, below⟩)
    · simpa [newestInWindow, inBounds, newerRevision] using tail

theorem point_fast_path_returns_newest (point : Deletion) (history : List Deletion)
    (key : Key) (lower upper : Revision)
    (inBounds : inWindow key lower upper point = true)
    (newest : ∀ deletion ∈ history, inWindow key lower upper deletion = true →
      deletion.revision ≤ point.revision) :
    newestInWindow key lower upper (point :: history) =
      (findDeletion ⟨some point, history⟩ key lower upper).map Deletion.revision := by
  have bound := newest_window_at_most history key lower upper point.revision newest
  cases result : newestInWindow key lower upper history with
  | none => simp [newestInWindow, inBounds, result, newerRevision, findDeletion, Option.filter]
  | some revision =>
    have below : revision ≤ point.revision := by simpa [result, Option.all] using bound
    simp [newestInWindow, inBounds, result, newerRevision, findDeletion, Option.filter,
      Nat.max_eq_left below]

/-- A replication source may replay only above the compaction watermark.
    Under this contract a replacement born after compaction still follows the
    old deletion in revision order, even without a point tombstone. -/
theorem compaction_watermark_preserves_lifetime_order (retiredAt watermark replacementBorn : Revision)
    (compacted : retiredAt ≤ watermark) (admissible : watermark < replacementBorn) :
    retiredAt < replacementBorn := Nat.lt_of_le_of_lt compacted admissible

def Evidence.all (evidence : Evidence) : List Deletion :=
  evidence.point.toList ++ evidence.history

/-- Compact the marker observed by the write transaction. In retaining
    mode, publication preserves the deletion evidence before clearing it. -/
def compactPoint (watermark : Revision) (retainsHistory : Bool) (evidence : Evidence) : Evidence :=
  match evidence.point with
  | none => evidence
  | some deleted =>
    if deleted.revision ≤ watermark then
      ⟨none, if retainsHistory then deleted :: evidence.history else evidence.history⟩
    else evidence

theorem compaction_preserves_all_retained_windows (watermark : Revision) (evidence : Evidence)
    (key : Key) (lower upper : Revision) :
    newestInWindow key lower upper (compactPoint watermark true evidence).all =
      newestInWindow key lower upper evidence.all := by
  rcases evidence with ⟨point, history⟩
  cases point with
  | none => rfl
  | some deleted =>
    by_cases eligible : deleted.revision ≤ watermark <;>
      simp [compactPoint, eligible, Evidence.all]

theorem compaction_keeps_concurrent_newer_marker (watermark : Revision) (retainsHistory : Bool)
    (newer : Deletion) (history : List Deletion) (above : watermark < newer.revision) :
    compactPoint watermark retainsHistory ⟨some newer, history⟩ = ⟨some newer, history⟩ := by
  simp [compactPoint, Nat.not_le_of_gt above]

def compactedNotices (key : Key) (watermark : Revision) (history : List Deletion) : List WireRecordEdit :=
  (history.filter (inWindow key 0 watermark)).map fun deleted => .deletion deleted.revision

theorem compacted_deletions_preserve_replacement_at_every_prefix {RowT : Type}
    (key : Key) (watermark birth : Revision) (history : List Deletion) (cache : List RowT)
    (apply : WireRecordEdit → List RowT → Option (List RowT)) (prefixLength : Nat)
    (bornLater : watermark < birth) :
    replayWireEdits birth apply cache ((compactedNotices key watermark history).take prefixLength) =
      some cache := by
  apply older_lifetime_events_preserve_every_prefix
  intro event member
  rcases List.mem_map.mp member with ⟨deleted, qualifying, rfl⟩
  have bounds := (List.mem_filter.mp qualifying).2
  have retired : deleted.revision ≤ watermark := by
    simp [inWindow] at bounds
    exact bounds.2
  exact ⟨deleted.revision, rfl, compaction_watermark_preserves_lifetime_order _ _ _ retired bornLater⟩

private def previous : Row Nat := ⟨4, 10, 21, 100⟩
private def replacement : Row Nat := ⟨4, 30, 31, 200⟩
private def oldDelete : Deletion := ⟨4, 10, 25⟩

example : [previous, replacement].filter (fun row => row.key != oldDelete.key) = [] := by decide
example : applyDeletion oldDelete [previous, previous, replacement, replacement] = [replacement, replacement] := by decide
example : findDeletion ⟨none, [oldDelete]⟩ 4 22 29 = some oldDelete := by decide
-- Treating a disabled index as unavailable loses an existing pending marker.
example : resolveDeletion none .unavailable 4 22 29 = none := by decide
example : resolveDeletion none (.pending [oldDelete]) 4 22 29 = some oldDelete := by decide
private def nextDelete : Deletion := ⟨4, 30, 35⟩
example : newestInWindow 4 20 40 [oldDelete, nextDelete] = some 35 := by decide
example : newestInWindow 4 20 34 [oldDelete, nextDelete] = some 25 := by decide

-- The scanned marker was eligible, but the point slot changed before commit.
example : (compactPoint 25 true ⟨some nextDelete, [oldDelete]⟩).point = some nextDelete := by decide
example : newestInWindow 4 20 25 (compactPoint 35 true ⟨some nextDelete, [oldDelete]⟩).all =
    some 25 := by decide
example : newestInWindow 4 26 35 (compactPoint 35 true ⟨some nextDelete, [oldDelete]⟩).all =
    some 35 := by decide

end Maryk.DeletionIdentity
