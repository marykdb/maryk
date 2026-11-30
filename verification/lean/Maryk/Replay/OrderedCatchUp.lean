import Std

namespace Maryk.OrderedCatchUp

set_option autoImplicit false

abbrev Key := Nat
abbrev Lifetime := Nat
abbrev Revision := Nat

/-- The payload stands for a complete projected value. List equality includes all metadata. -/
structure Row (Payload : Type) where
  key : Key
  lifetime : Lifetime
  revision : Revision
  payload : Payload
  deriving DecidableEq, Repr

/-- Independent query over primary rows, with a caller-supplied total scan order. -/
def scan {Primary Payload : Type} (primary : List (Row Primary))
    (accepts : Row Primary → Bool) (ordered : Row Primary → Row Primary → Bool)
    (limit : Nat) (project : Primary → Payload) : List (Row Payload) :=
  (((primary.filter accepts).mergeSort ordered).take limit).map fun row =>
    { row with payload := project row.payload }

/-- Traverse request positions, so a repeated point key gives repeated results. -/
def points {Primary Payload : Type} (primary : List (Row Primary)) (keys : List Key)
    (accepts : Row Primary → Bool) (project : Primary → Payload) : List (Row Payload) :=
  keys.filterMap fun key =>
    (primary.find? fun row => row.key == key && accepts row).map fun row =>
      { row with payload := project row.payload }

def pointPositions (repeated : Bool) (keys : List Key) (visible : Key → Bool) : List Key :=
  (if repeated then keys else keys.eraseDups).filter visible

/-- One membership change cannot insert or move any other point key. -/
theorem entering_point_preserves_other_positions (repeated : Bool) (keys : List Key)
    (visible : Key → Bool) (entering : Key) :
    (pointPositions repeated keys (fun key => key == entering || visible key)).filter (· != entering) =
      (pointPositions repeated keys visible).filter (· != entering) := by
  simp only [pointPositions, List.filter_filter]
  congr 1
  funext key
  change (!(key == entering) && (key == entering || visible key)) =
    (!(key == entering) && visible key)
  cases (key == entering) <;> simp

example : pointPositions false [1, 2, 1] (· == 1) = [1] := by decide
example : pointPositions true [1, 2, 1] (fun _ => true) = [1, 2, 1] := by decide
example : pointPositions false [1, 2, 1] (fun _ => true) = [1, 2] := by decide

/-- A hidden edit leaves the projected payload intact and advances the record revision. -/
def reviseOccurrence {Payload : Type} (key : Key) (revision : Revision)
    (row : Row Payload) : Row Payload :=
  if row.key = key then { row with revision := revision } else row

theorem projected_revision_agrees_with_primary {Primary Payload : Type}
    (edit : Primary → Primary) (project : Primary → Payload) (key : Key) (revision : Revision)
    (rows : List (Row Primary)) (hidden : ∀ value, project (edit value) = project value) :
    (rows.map (fun row => { row with payload := project row.payload })).map (reviseOccurrence key revision) =
      (rows.map (fun row => if row.key = key then
        { row with revision := revision, payload := edit row.payload } else row)).map
        (fun row => { row with payload := project row.payload }) := by
  simp only [List.map_map, Function.comp_def]
  apply List.map_congr_left
  intro row _
  by_cases same : row.key = key <;> simp [reviseOccurrence, same, hidden]

theorem projected_revision_preserves_positions {Payload : Type}
    (rows : List (Row Payload)) (key : Key) (revision : Revision) :
    (rows.map (reviseOccurrence key revision)).map Row.key = rows.map Row.key := by
  simp only [List.map_map, Function.comp_def]
  apply List.map_congr_left
  intro row _
  by_cases same : row.key = key <;> simp [reviseOccurrence, same]

theorem projected_revision_preserves_payloads {Payload : Type}
    (rows : List (Row Payload)) (key : Key) (revision : Revision) :
    (rows.map (reviseOccurrence key revision)).map Row.payload = rows.map Row.payload := by
  simp only [List.map_map, Function.comp_def]
  apply List.map_congr_left
  intro row _
  by_cases same : row.key = key <;> simp [reviseOccurrence, same]

theorem projection_revision_prefix_preserves_layout {Payload : Type}
    (rows : List (Row Payload)) (key : Key) (revision : Revision) (processed : Nat) :
    let partialCache := (rows.take processed).map (reviseOccurrence key revision) ++ rows.drop processed
    partialCache.map Row.key = rows.map Row.key ∧ partialCache.map Row.payload = rows.map Row.payload := by
  dsimp
  simp only [List.map_append, projected_revision_preserves_positions, projected_revision_preserves_payloads]
  simp only [← List.map_append, List.take_append_drop, and_self]

private def hiddenEditCache : List (Row Nat) := [⟨1, 1, 2, 8⟩, ⟨2, 1, 2, 9⟩, ⟨1, 1, 2, 8⟩]

example : (hiddenEditCache.map (reviseOccurrence 1 3)).map Row.revision = [3, 2, 3] := by decide
example : hiddenEditCache ≠ hiddenEditCache.map (reviseOccurrence 1 3) := by decide

inductive Edit (RowT : Type)
  | trim (length : Nat)
  | insert (index : Nat) (row : RowT)
  deriving Repr

def applyEdit {RowT : Type} (cache : List RowT) : Edit RowT → Option (List RowT)
  | .trim length => if length ≤ cache.length then some (cache.take length) else none
  | .insert index row =>
    if index ≤ cache.length then some (cache.take index ++ row :: cache.drop index)
    else none

def pointInsertionIndex (rank : Key → Nat) (active : List Key) (key : Key) : Nat :=
  (active.filter fun previous => rank previous < rank key).length

theorem point_insertion_safe (rank : Key → Nat) (active : List Key) (key : Key) :
    ∃ next, applyEdit active (.insert (pointInsertionIndex rank active key) key) = some next := by
  have bounded : pointInsertionIndex rank active key ≤ active.length := List.length_filter_le ..
  simp [applyEdit, bounded]

theorem point_insertion_exact (rank : Key → Nat) (left right : List Key) (key : Key)
    (earlier : ∀ previous ∈ left, rank previous < rank key)
    (later : ∀ previous ∈ right, ¬rank previous < rank key) :
    applyEdit (left ++ right) (.insert (pointInsertionIndex rank (left ++ right) key) key) =
      some (left ++ key :: right) := by
  have before : left.filter (fun previous => rank previous < rank key) = left :=
    List.filter_eq_self.mpr (by simpa using earlier)
  have after : right.filter (fun previous => rank previous < rank key) = [] :=
    List.filter_eq_nil_iff.mpr (by simpa using later)
  simp [pointInsertionIndex, List.filter_append, before, after, applyEdit]

def replay {RowT : Type} (cache : List RowT) : List (Edit RowT) → Option (List RowT)
  | [] => some cache
  | edit :: rest => (applyEdit cache edit).bind fun next => replay next rest

def appendEdits {RowT : Type} (index : Nat) : List RowT → List (Edit RowT)
  | [] => []
  | row :: rest => .insert index row :: appendEdits (index + 1) rest

/-- Keep a common prefix, discard the stale suffix, and emit snapshot insertions
    left to right. This is a candidate streaming algorithm for a complete snapshot. -/
def sharedPrefixLength {RowT : Type} [DecidableEq RowT] : List RowT → List RowT → Nat
  | a :: as, b :: bs => if a = b then 1 + sharedPrefixLength as bs else 0
  | _, _ => 0

def plan {RowT : Type} [DecidableEq RowT] (cache target : List RowT) : List (Edit RowT) :=
  let prefixLength := sharedPrefixLength cache target
  .trim prefixLength :: appendEdits prefixLength (target.drop prefixLength)

theorem sharedPrefix_valid {RowT : Type} [DecidableEq RowT] (cache target : List RowT) :
    sharedPrefixLength cache target ≤ cache.length ∧
    sharedPrefixLength cache target ≤ target.length ∧
    cache.take (sharedPrefixLength cache target) = target.take (sharedPrefixLength cache target) := by
  induction cache generalizing target with
  | nil => simp [sharedPrefixLength]
  | cons a as ih =>
    cases target with
    | nil => simp [sharedPrefixLength]
    | cons b bs =>
      by_cases h : a = b
      · subst b
        obtain ⟨hc, ht, he⟩ := ih bs
        simp [sharedPrefixLength, Nat.add_comm 1, hc, ht, he]
      · simp [sharedPrefixLength, h]

theorem replay_appendEdits {RowT : Type} (cache suffix : List RowT) :
    replay cache (appendEdits cache.length suffix) = some (cache ++ suffix) := by
  induction suffix generalizing cache with
  | nil => simp [appendEdits, replay]
  | cons row rest ih =>
    have hlen : (cache ++ [row]).length = cache.length + 1 := by simp
    simpa [appendEdits, replay, applyEdit, List.append_assoc] using ih (cache ++ [row])

def pointResume {RowT : Type} (target : List RowT) : List (Edit RowT) :=
  .trim 0 :: appendEdits 0 target

private theorem take_appendEdits {RowT : Type} (count index : Nat) (rows : List RowT) :
    (appendEdits index rows).take count = appendEdits index (rows.take count) := by
  induction count generalizing index rows with
  | zero => rfl
  | succ n ih =>
    cases rows with
    | nil => rfl
    | cons row rest => simp [appendEdits, ih]

/-- At every emitted prefix after the reset, the cache contains exactly the
    corresponding prefix of the opening snapshot, even when the old cache was partial. -/
theorem point_resume_prefix {RowT : Type} (old target : List RowT) (arrived : Nat) :
    replay old ((pointResume target).take (arrived + 1)) = some (target.take arrived) := by
  simpa [pointResume, replay, applyEdit, take_appendEdits] using
    replay_appendEdits ([] : List RowT) (target.take arrived)

/-- An interrupted opening can leave the cache at any emitted prefix. A retry
    reconstructs the newly captured snapshot regardless of that partial cache. -/
theorem point_resume_retry {RowT : Type} (old firstSnapshot nextSnapshot : List RowT) (arrived : Nat) :
    (replay old ((pointResume firstSnapshot).take (arrived + 1))).bind
      (fun cachedPrefix => replay cachedPrefix (pointResume nextSnapshot)) = some nextSnapshot := by
  rw [point_resume_prefix]
  simpa [pointResume, replay, applyEdit] using
    replay_appendEdits ([] : List RowT) nextSnapshot

theorem point_resume_exact {Primary Payload : Type} (old : List (Row Payload))
    (primary : List (Row Primary)) (keys : List Key) (accepts : Row Primary → Bool)
    (project : Primary → Payload) :
    let expected := points primary keys accepts project
    replay old (pointResume expected) = some expected := by
  dsimp
  simpa [pointResume, replay, applyEdit] using
    replay_appendEdits ([] : List (Row Payload)) (points primary keys accepts project)

theorem exact_reconstruction {RowT : Type} [DecidableEq RowT] (cache target : List RowT) :
    replay cache (plan cache target) = some target := by
  obtain ⟨hc, ht, he⟩ := sharedPrefix_valid cache target
  unfold plan
  rw [replay]
  simp [applyEdit, hc]
  have hlen := List.length_take (i := sharedPrefixLength cache target) (l := cache)
  rw [Nat.min_eq_left hc] at hlen
  have h := replay_appendEdits (cache.take (sharedPrefixLength cache target))
    (target.drop (sharedPrefixLength cache target))
  rw [hlen, he, List.take_append_drop] at h
  rw [he]
  exact h

theorem replay_append {RowT : Type} (cache : List RowT) (first rest : List (Edit RowT)) :
    replay cache (first ++ rest) = (replay cache first).bind (fun next => replay next rest) := by
  induction first generalizing cache with
  | nil => rfl
  | cons edit first ih =>
    simp only [List.cons_append, replay]
    cases applyEdit cache edit <;> simp [ih]

theorem successful_replay_has_safe_prefix {RowT : Type} (cache target : List RowT)
    (first rest : List (Edit RowT)) (success : replay cache (first ++ rest) = some target) :
    ∃ current, replay cache first = some current := by
  rw [replay_append] at success
  cases hp : replay cache first with
  | none => simp [hp] at success
  | some current => exact ⟨current, rfl⟩

theorem prefix_safe {RowT : Type} [DecidableEq RowT] (cache target : List RowT)
    (first rest : List (Edit RowT)) (split : plan cache target = first ++ rest) :
    ∃ current, replay cache first = some current := by
  apply successful_replay_has_safe_prefix cache target first rest
  rw [← split]
  exact exact_reconstruction cache target

/-- Inserts use final indices in increasing order; retained rows supply the
    other slots, in their target order. -/
def insertMissing {RowT : Type} (retain : RowT → Bool) (index : Nat) :
    List RowT → List (Edit RowT)
  | [] => []
  | row :: later =>
    let rest := insertMissing retain (index + 1) later
    if retain row then rest else .insert index row :: rest

theorem replay_insertMissing {RowT : Type} (retain : RowT → Bool) (already target : List RowT) :
    replay (already ++ target.filter retain) (insertMissing retain already.length target) =
      some (already ++ target) := by
  induction target generalizing already with
  | nil => simp [insertMissing, replay]
  | cons row later ih =>
    cases h : retain row with
    | false =>
      simpa [insertMissing, replay, applyEdit, h, List.append_assoc] using ih (already ++ [row])
    | true =>
      simpa [insertMissing, h, List.append_assoc] using ih (already ++ [row])

theorem sorted_insertions_prefix_safe {RowT : Type} (retain : RowT → Bool) (target : List RowT)
    (first rest : List (Edit RowT)) (split : insertMissing retain 0 target = first ++ rest) :
    ∃ current, replay (target.filter retain) first = some current := by
  apply successful_replay_has_safe_prefix (target.filter retain) target first rest
  rw [← split]
  simpa using replay_insertMissing retain [] target

/-- The wire's view-only removal clears every cached occurrence of a key. -/
def removeKeys {RowT KeyT : Type} [DecidableEq KeyT] (keyOf : RowT → KeyT)
    (cache : List RowT) : List KeyT → List RowT
  | [] => cache
  | key :: other => removeKeys keyOf (cache.filter fun row => keyOf row != key) other

theorem removeKeys_eq_filter {RowT KeyT : Type} [DecidableEq KeyT] (keyOf : RowT → KeyT)
    (cache : List RowT) (keys : List KeyT) :
    removeKeys keyOf cache keys = cache.filter (fun row => decide (keyOf row ∉ keys)) := by
  induction keys generalizing cache with
  | nil =>
    exact (List.filter_eq_self.mpr (by simp)).symm
  | cons key other ih =>
    rw [removeKeys, ih, List.filter_filter]
    congr 1
    funext row
    by_cases same : keyOf row = key <;> simp [same]

theorem equal_survivors_of_key_order {RowT KeyT : Type} (keyOf : RowT → KeyT)
    (cached expected : List RowT) (order : cached.map keyOf = expected.map keyOf)
    (unchanged : ∀ old ∈ cached, ∀ new ∈ expected, keyOf old = keyOf new → old = new) :
    cached = expected := by
  induction cached generalizing expected with
  | nil => simpa using order
  | cons old rest ih =>
    cases expected with
    | nil => simp at order
    | cons new later =>
      obtain ⟨sameKey, sameOrder⟩ := List.cons.inj order
      have sameRow := unchanged old (by simp) new (by simp) sameKey
      congr 1
      exact ih later sameOrder fun a ha b hb same => unchanged a (by simp [ha]) b (by simp [hb]) same

/-- Once the server's retained-order check succeeds, the removal phase leaves
    exactly the retained target subsequence. Each insertion prefix is then valid. -/
theorem reconcile_opening {RowT KeyT : Type} [DecidableEq KeyT] (keyOf : RowT → KeyT)
    (cache target : List RowT) (departures : List KeyT) (retain : RowT → Bool)
    (survivors : cache.filter (fun row => decide (keyOf row ∉ departures)) = target.filter retain) :
    replay (removeKeys keyOf cache departures) (insertMissing retain 0 target) = some target := by
  rw [removeKeys_eq_filter, survivors]
  simpa using replay_insertMissing retain [] target

/-- At zero there is no earlier revision from which to retain cached rows. -/
theorem zero_opening_replaces_all {RowT KeyT : Type} [DecidableEq KeyT] (keyOf : RowT → KeyT)
    (cache target : List RowT) :
    replay (removeKeys keyOf cache (cache.map keyOf)) (insertMissing (fun _ => false) 0 target) =
      some target := by
  apply reconcile_opening
  have targetEmpty : target.filter (fun _ => false) = [] :=
    List.filter_eq_nil_iff.mpr (by simp)
  rw [targetEmpty]
  apply List.filter_eq_nil_iff.mpr
  intro row member
  simpa using (List.mem_map_of_mem (f := keyOf) member)

inductive OpeningRemoval
  | membership (key : Key)
  | record (key : Key) (revision : Revision)
  deriving DecidableEq, Repr

/-- In the opening wire model, the lifetime field is the row's creation revision. -/
def OpeningRemoval.removes {Payload : Type} (event : OpeningRemoval) (row : Row Payload) : Bool :=
  match event with
  | .membership key => row.key == key
  | .record key version => row.key == key && decide (row.lifetime ≤ version)

def applyOpeningRemovals {Payload : Type} (cache : List (Row Payload)) :
    List OpeningRemoval → List (Row Payload)
  | [] => cache
  | event :: rest => applyOpeningRemovals (cache.filter fun row => !event.removes row) rest

/-- The shared planner counts only unconditional membership removals against
    the declaration. Refreshed rows use target order, followed by other keys. -/
def openingRemovals (declared target : List Key) (prior : List OpeningRemoval) : List OpeningRemoval :=
  let pending := declared.eraseDups.filter fun key => .membership key ∉ prior
  let refresh := target.eraseDups.filter (· ∈ pending)
  prior ++ (refresh ++ pending.filter (· ∉ target)).map OpeningRemoval.membership

theorem opening_removals_cover_declaration (declared target : List Key) (prior : List OpeningRemoval)
    (key : Key) (present : key ∈ declared) : .membership key ∈ openingRemovals declared target prior := by
  by_cases old : OpeningRemoval.membership key ∈ prior
  · exact List.mem_append_left _ old
  rw [openingRemovals, List.mem_append]
  apply Or.inr
  apply List.mem_map_of_mem
  by_cases found : key ∈ target <;> simp [found, old, present]

private theorem survived_opening_removals {Payload : Type} (row : Row Payload)
    (cache : List (Row Payload)) (events : List OpeningRemoval)
    (remains : row ∈ applyOpeningRemovals cache events) :
    row ∈ cache ∧ OpeningRemoval.membership row.key ∉ events := by
  induction events generalizing cache with
  | nil => exact ⟨remains, by simp⟩
  | cons event rest ih =>
    obtain ⟨before, missing⟩ := ih _ remains
    obtain ⟨original, kept⟩ := List.mem_filter.mp before
    refine ⟨original, ?_⟩
    simp only [List.mem_cons, not_or]
    refine ⟨?_, missing⟩
    intro same
    subst event
    simp [OpeningRemoval.removes] at kept

/-- All declared rows are gone after the removal phase, regardless of the
    relative order of historical deletions and membership removals. -/
theorem opening_removals_clear_cache {Payload : Type} (cache : List (Row Payload))
    (events : List OpeningRemoval)
    (covered : ∀ key ∈ cache.map Row.key, OpeningRemoval.membership key ∈ events) :
    applyOpeningRemovals cache events = [] := by
  apply List.eq_nil_iff_forall_not_mem.mpr
  intro row remains
  obtain ⟨old, missing⟩ := survived_opening_removals row cache events remains
  exact missing (covered row.key (List.mem_map_of_mem old))

/-- The chronological sort must place the removal phase before snapshots and
    preserve their order. The phase clears the declaration even when an actual
    delete belongs to a lifetime older than the cached one. -/
theorem full_scan_refresh_matches_primary {Primary Payload : Type} (cache : List (Row Payload))
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (ordered : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (prior : List OpeningRemoval) (events : List OpeningRemoval)
    (orderedEvents : events.Perm (openingRemovals (cache.map Row.key)
      ((scan primary accepts ordered limit project).map Row.key) prior)) :
    let target := scan primary accepts ordered limit project
    let cleared := applyOpeningRemovals cache events
    let additions := appendEdits 0 target
    replay cleared additions = some target ∧
      ∀ count, replay cleared (additions.take count) = some (target.take count) := by
  dsimp
  rw [opening_removals_clear_cache cache events (fun key present =>
    orderedEvents.mem_iff.mpr (opening_removals_cover_declaration _ _ _ key present))]
  refine ⟨replay_appendEdits [] _, ?_⟩
  intro count
  rw [take_appendEdits]
  exact replay_appendEdits [] _

private def cacheAfterBackup : List (Row Nat) := [⟨1, 30, 30, 100⟩, ⟨2, 10, 10, 200⟩]
private def olderRecordDeletion : OpeningRemoval := .record 1 20

-- An older deletion correctly leaves the newer cached lifetime alone.
example : applyOpeningRemovals cacheAfterBackup [olderRecordDeletion] = cacheAfterBackup := by decide

-- The opening still clears every cache row before inserting the recovered view.
example : applyOpeningRemovals cacheAfterBackup (openingRemovals [1, 2] [2] [olderRecordDeletion]) = [] := by decide

-- Repeated declarations and an already planned membership removal produce no new duplicate.
example : openingRemovals [1, 1, 2, 2] [2] [OpeningRemoval.membership 1] =
    [OpeningRemoval.membership 1, OpeningRemoval.membership 2] := by decide

private def cachedBeforeRestore : Row Nat := ⟨1, 1, 10, 100⟩
private def restoredAtSameRevision : Row Nat := ⟨1, 2, 10, 200⟩
-- Retaining by key and last revision would leave the old payload.
example : cachedBeforeRestore.key = restoredAtSameRevision.key ∧
    cachedBeforeRestore.revision = restoredAtSameRevision.revision ∧
    cachedBeforeRestore.payload ≠ restoredAtSameRevision.payload := by decide

-- A reconnect that repeats the original cache declaration can issue an
-- insertion for a row already applied during the first connection.
example : replay (removeKeys id [1, 2] [2]) (insertMissing (· == 1) 0 [1, 3]) =
    some [1, 3] := by decide

example : replay (removeKeys id [1, 3] [2]) (insertMissing (· == 1) 0 [1, 3]) =
    some [1, 3, 3] := by decide

/-- A fresh scan after a transport interruption can use the same reset and
    ordered snapshot protocol as point openings, regardless of what was received. -/
theorem scan_retry_reconstructs {Primary Payload : Type} (old : List (Row Payload))
    (earlier : List (Edit (Row Payload))) (cached : List (Row Payload))
    (delivered : replay old earlier = some cached)
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (ordered : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload) :
    let expected := scan primary accepts ordered limit project
    replay old (earlier ++ pointResume expected) = some expected := by
  dsimp
  rw [replay_append, delivered]
  simpa [pointResume, replay, applyEdit] using
    replay_appendEdits ([] : List (Row Payload))
      (scan primary accepts ordered limit project)

/-- A retry without a declared cache needs a complete opening. A peer that
    cannot supply it must report a gap before emitting edits. -/
def retryScanEdits {RowT : Type} (completeSnapshots : Bool) (snapshot : List RowT) :
    Option (List (Edit RowT)) :=
  if completeSnapshots then some (pointResume snapshot) else none

theorem retry_scan_rebuilds_any_received_prefix_or_signals_gap
    {RowT : Type} (old snapshot : List RowT) (earlier : List (Edit RowT))
    (cached : List RowT) (delivered : replay old earlier = some cached)
    (completeSnapshots : Bool) :
    (retryScanEdits completeSnapshots snapshot).bind (fun edits => replay old (earlier ++ edits)) =
      if completeSnapshots then some snapshot else none := by
  cases completeSnapshots
  · rfl
  · change replay old (earlier ++ pointResume snapshot) = some snapshot
    rw [replay_append, delivered]
    simpa [pointResume, replay, applyEdit] using replay_appendEdits ([] : List RowT) snapshot

theorem scan_retry_checkpoint (prior fresh : Revision) :
    prior ≤ max prior fresh ∧ fresh ≤ max prior fresh := by
  exact ⟨Nat.le_max_left .., Nat.le_max_right ..⟩

theorem scan_retry_checkpoint_bounded (prior fresh upper : Revision)
    (priorBounded : prior ≤ upper) (freshBounded : fresh ≤ upper) :
    max prior fresh ≤ upper := by
  exact Nat.max_le_of_le_of_le priorBounded freshBounded

structure SnapshotRevisionEnvelope where
  eventRevision : Revision
  recordRevision : Option Revision

def effectiveRecordRevision (row : SnapshotRevisionEnvelope) : Revision :=
  row.recordRevision.getD row.eventRevision

def snapshotRevisionEnvelope (checkpoint revision : Revision) : SnapshotRevisionEnvelope :=
  ⟨checkpoint, if revision = checkpoint then none else some revision⟩

theorem opening_snapshot_keeps_record_revision (checkpoint revision : Revision) :
    effectiveRecordRevision (snapshotRevisionEnvelope checkpoint revision) = revision := by
  by_cases atCheckpoint : revision = checkpoint <;>
    simp [snapshotRevisionEnvelope, effectiveRecordRevision, atCheckpoint]

def raiseSnapshotCheckpoint (minimum : Revision) (row : SnapshotRevisionEnvelope) :
    SnapshotRevisionEnvelope :=
  if row.eventRevision < minimum then
    ⟨minimum, some (effectiveRecordRevision row)⟩
  else row

theorem retry_keeps_snapshot_record_revision (minimum : Revision) (row : SnapshotRevisionEnvelope) :
    effectiveRecordRevision (raiseSnapshotCheckpoint minimum row) = effectiveRecordRevision row := by
  by_cases raised : row.eventRevision < minimum
  · simp [raiseSnapshotCheckpoint, raised, effectiveRecordRevision]
  · simp [raiseSnapshotCheckpoint, raised]

theorem retry_snapshot_checkpoint_does_not_regress (minimum : Revision) (row : SnapshotRevisionEnvelope) :
    minimum ≤ (raiseSnapshotCheckpoint minimum row).eventRevision := by
  by_cases raised : row.eventRevision < minimum
  · simp [raiseSnapshotCheckpoint, raised]
  · simpa [raiseSnapshotCheckpoint, raised] using Nat.le_of_not_gt raised

theorem reconstruct_scan {Primary Payload : Type} [DecidableEq Payload]
    (cache : List (Row Payload)) (primary : List (Row Primary))
    (accepts : Row Primary → Bool) (ordered : Row Primary → Row Primary → Bool)
    (limit : Nat) (project : Primary → Payload) :
    let expected := scan primary accepts ordered limit project
    replay cache (plan cache expected) = some expected :=
  exact_reconstruction cache _

theorem reconstruct_points {Primary Payload : Type} [DecidableEq Payload]
    (cache : List (Row Payload)) (primary : List (Row Primary))
    (keys : List Key) (accepts : Row Primary → Bool) (project : Primary → Payload) :
    let expected := points primary keys accepts project
    replay cache (plan cache expected) = some expected :=
  exact_reconstruction cache _

/-- A finite response replaces a matching row from a complete snapshot. -/
def replaceRow {Payload : Type} (snapshot : Row Payload) (row : Row Payload) : Row Payload :=
  if row.key = snapshot.key then snapshot else row

theorem replacement_removes_stale_payload {Payload : Type}
    (old snapshot : Row Payload) (sameKey : old.key = snapshot.key) :
    replaceRow snapshot old = snapshot := by
  simp [replaceRow, sameKey]

def responseCheckpoint (fromRevision observed : Revision) (upper : Option Revision) : Revision :=
  let checkpoint := max (fromRevision - 1) observed
  upper.elim checkpoint fun ceiling => min ceiling checkpoint

theorem checkpoint_stable (fromRevision observed : Revision) (upper : Option Revision)
    (shrunk : observed ≤ fromRevision - 1) :
    responseCheckpoint fromRevision observed upper =
      upper.elim (fromRevision - 1) (fun ceiling => min ceiling (fromRevision - 1)) := by
  simp [responseCheckpoint, Nat.max_eq_left shrunk]

theorem checkpoint_bounded (fromRevision observed upper : Revision) :
    responseCheckpoint fromRevision observed (some upper) ≤ upper := by
  exact Nat.min_le_left ..

/-- A finite response transports the primary snapshot alongside the
    chronological events. Validate its query checkpoint and key order. -/
def acceptFiniteView {Payload : Type} (keys : List Key) (checkpoint viewCheckpoint : Revision)
    (view : List (Row Payload)) (deletionSlots : Nat) : Option (List (Row Payload)) :=
  if checkpoint = viewCheckpoint ∧ keys = (view.map Row.key).take keys.length ∧
      view.length - keys.length ≤ deletionSlots then some view else none

theorem finite_ordered_view_reconstructs {Primary Payload : Type}
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (ordered : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (fromRevision observed : Revision) (upper : Option Revision) :
    let target := scan primary accepts ordered limit project
    let checkpoint := responseCheckpoint fromRevision observed upper
    acceptFiniteView (target.map Row.key) checkpoint checkpoint target 0 = some target := by
  simp [acceptFiniteView]
  exact (List.take_of_length_le (by simp)).symm

theorem inconsistent_finite_view_rejected {Payload : Type} (keys : List Key)
    (checkpoint viewCheckpoint : Revision) (view : List (Row Payload)) (deletionSlots : Nat)
    (inconsistent : checkpoint ≠ viewCheckpoint ∨
      keys ≠ (view.map Row.key).take keys.length ∨ deletionSlots < view.length - keys.length) :
    acceptFiniteView keys checkpoint viewCheckpoint view deletionSlots = none := by
  rcases inconsistent with different | different | insufficient
  · simp [acceptFiniteView, different]
  · simp [acceptFiniteView, different]
  · simp [acceptFiniteView, Nat.not_le.mpr insufficient]

theorem finite_point_view_reconstructs {Primary Payload : Type}
    (primary : List (Row Primary)) (requested : List Key) (accepts : Row Primary → Bool)
    (project : Primary → Payload) (fromRevision observed : Revision) (upper : Option Revision) :
    let target := points primary requested accepts project
    let checkpoint := responseCheckpoint fromRevision observed upper
    acceptFiniteView (target.map Row.key) checkpoint checkpoint target 0 = some target := by
  simp [acceptFiniteView]
  exact (List.take_of_length_le (by simp)).symm

/-- A merged key-ordered slot is either a primary row or an absent key with
    retained deletion evidence. A reused live key keeps its primary slot. -/
def chronologicalScanRows {Payload : Type} (merged : List (Option (Row Payload)))
    (limit : Nat) : List (Row Payload) :=
  (merged.take limit).filterMap id

theorem retained_deletion_slots_preserve_finite_view {Payload : Type}
    (merged : List (Option (Row Payload))) (limit : Nat) (checkpoint : Revision) :
    let selected := merged.take limit
    let chronological := chronologicalScanRows merged limit
    let view := (merged.filterMap id).take limit
    acceptFiniteView (chronological.map Row.key) checkpoint checkpoint view
      (selected.length - chronological.length) = some view := by
  dsimp [chronologicalScanRows]
  let selected := merged.take limit
  let chronological := selected.filterMap id
  let live := merged.filterMap id
  have startsLive : chronological <+: live := (List.take_prefix limit merged).filterMap id
  have small : chronological.length ≤ limit :=
    Nat.le_trans (List.length_filterMap_le id selected) (List.length_take_le limit merged)
  have within : chronological <+: live.take limit := by
    rw [List.prefix_iff_eq_take] at startsLive ⊢
    rw [List.take_take, Nat.min_eq_left small]
    exact startsLive
  have keyPrefix := List.prefix_iff_eq_take.mp (within.map Row.key)
  have viewFits : (live.take limit).length ≤ selected.length := by
    rw [show selected.length = min limit merged.length from List.length_take]
    exact Nat.le_min_of_le_of_le (List.length_take_le limit live)
      (Nat.le_trans (List.length_take_le' limit live) (List.length_filterMap_le id merged))
  have evidence := Nat.sub_le_sub_right viewFits chronological.length
  change acceptFiniteView (chronological.map Row.key) checkpoint checkpoint (live.take limit)
    (selected.length - chronological.length) = some (live.take limit)
  rw [acceptFiniteView, ite_eq_left ⟨rfl, keyPrefix, by simpa using evidence⟩]

theorem finite_scan_with_deletions_matches_primary {Primary Payload : Type}
    (primary : List (Row Primary)) (accepts : Row Primary → Bool)
    (ordered : Row Primary → Row Primary → Bool) (limit : Nat) (project : Primary → Payload)
    (merged : List (Option (Row Payload))) (checkpoint : Revision)
    (samePrimaryOrder : merged.filterMap id =
      ((primary.filter accepts).mergeSort ordered).map
        (fun row => ({ row with payload := project row.payload } : Row Payload))) :
    let chronological := chronologicalScanRows merged limit
    let expected := scan primary accepts ordered limit project
    acceptFiniteView (chronological.map Row.key) checkpoint checkpoint expected
      ((merged.take limit).length - chronological.length) = some expected := by
  have sameView : (merged.filterMap id).take limit = scan primary accepts ordered limit project := by
    rw [samePrimaryOrder]
    simp [scan, List.map_take]
  rw [← sameView]
  exact retained_deletion_slots_preserve_finite_view merged limit checkpoint

example :
    let row : Row Nat := ⟨2, 1, 4, 18⟩
    let merged := [none, some row]
    chronologicalScanRows merged 1 = [] ∧ acceptFiniteView [] 3 3 [row] 1 = some [row] := by
  decide

private theorem rank_count_of_selected (rank : Key → Nat) (ranked : List Key)
    (limit : Nat) (candidate : Key)
    (ordered : ranked.Pairwise fun a b => rank a < rank b)
    (selected : candidate ∈ ranked.take limit) :
    (ranked.filter fun key => rank key < rank candidate).length < limit := by
  obtain ⟨before, after, split⟩ := List.append_of_mem selected
  have unfoldRanked : ranked = before ++ candidate :: (after ++ ranked.drop limit) := by
    calc
      ranked = ranked.take limit ++ ranked.drop limit := (List.take_append_drop limit ranked).symm
      _ = before ++ candidate :: (after ++ ranked.drop limit) := by rw [split]; simp
  have tailOrdered : (candidate :: (after ++ ranked.drop limit)).Pairwise
      (fun a b => rank a < rank b) :=
    (List.pairwise_append.mp (unfoldRanked ▸ ordered)).2.1
  have noEarlier : (candidate :: (after ++ ranked.drop limit)).filter
      (fun key => rank key < rank candidate) = [] := by
    rw [List.filter_eq_nil_iff]
    intro key included
    simp only [List.mem_cons] at included
    rcases included with rfl | tail
    · simp
    · have later := List.rel_of_pairwise_cons tailOrdered tail
      simp [Nat.not_lt.mpr (Nat.le_of_lt later)]
  have count : (ranked.filter fun key => rank key < rank candidate).length ≤ before.length := by
    conv => lhs; rw [unfoldRanked]
    simp only [List.filter_append, noEarlier, List.append_nil]
    exact List.length_filter_le ..
  have within : (ranked.take limit).length ≤ limit := List.length_take_le ..
  rw [split] at within
  simp only [List.length_append, List.length_cons] at within
  omega

/-- Every pruned key has a full set of distinct keys ahead of it, even if
    those keys also occur in the live window or in later notifications. -/
theorem pruned_deletion_cannot_reenter (rank : Key → Nat)
    (retained ranked : List Key) (limit : Nat) (candidate : Key)
    (ordered : ranked.Pairwise fun a b => rank a < rank b)
    (distinct : retained.Nodup) (full : limit ≤ retained.length)
    (before : ∀ key ∈ retained, rank key < rank candidate)
    (included : retained ⊆ ranked) :
    candidate ∉ ranked.take limit := by
  intro selected
  have subset : retained ⊆ ranked.filter (fun key => rank key < rank candidate) := by
    intro key member
    exact List.mem_filter.mpr ⟨included member, by simpa using before key member⟩
  have enough := distinct.length_le_of_subset subset
  have tooFew := rank_count_of_selected rank ranked limit candidate ordered selected
  omega

private theorem take_after_filter_preserving_prefix {α : Type} (keep : α → Bool)
    (ranked : List α) (limit : Nat) (kept : ∀ key ∈ ranked.take limit, keep key) :
    (ranked.filter keep).take limit = ranked.take limit := by
  have prefixUnchanged := List.filter_eq_self.mpr kept
  by_cases enough : limit ≤ ranked.length
  · have lengthExact : (ranked.take limit).length = limit := by
      simp [List.length_take, Nat.min_eq_left enough]
    calc
      (ranked.filter keep).take limit =
          (((ranked.take limit) ++ ranked.drop limit).filter keep).take limit := by
        rw [List.take_append_drop]
      _ = ranked.take limit := by
        rw [List.filter_append, prefixUnchanged, List.take_append_of_le_length (Nat.le_of_eq lengthExact.symm)]
        exact List.take_of_length_le (Nat.le_of_eq lengthExact)
  · have takeAll : ranked.take limit = ranked :=
      List.take_of_length_le (Nat.le_of_lt (Nat.lt_of_not_ge enough))
    rw [takeAll] at prefixUnchanged
    rw [prefixUnchanged]

/-- Sorting and removing a batch's suffix gives the same final window as
    keeping all candidates until the final merge with live and later keys. -/
theorem pruning_preserves_merged_window (rank : Key → Nat) (batch ranked : List Key) (limit : Nat)
    (full : limit ≤ batch.length) (orderedBatch : batch.Pairwise fun a b => rank a < rank b)
    (orderedMerged : ranked.Pairwise fun a b => rank a < rank b)
    (survivorsIncluded : batch.take limit ⊆ ranked) :
    (ranked.filter fun key => key ∉ batch.drop limit).take limit = ranked.take limit := by
  apply take_after_filter_preserving_prefix
  intro key selected
  apply decide_eq_true
  intro discarded
  have orderedParts : ((batch.take limit) ++ batch.drop limit).Pairwise
      (fun a b => rank a < rank b) := by simpa using orderedBatch
  have better := (List.pairwise_append.mp orderedParts).2.2
  have distinct : (batch.take limit).Nodup := orderedBatch.take.imp fun lt equal =>
    (Nat.ne_of_lt lt) (congrArg rank equal)
  have size : limit ≤ (batch.take limit).length := by
    simp [List.length_take, Nat.min_eq_left full]
  exact pruned_deletion_cannot_reenter rank (batch.take limit) ranked limit key
    orderedMerged distinct size (fun other member => better other member key discarded)
    survivorsIncluded selected

/-- ScanUpdatesRequest bounds both list lengths and the twice-limit pruning trigger. -/
theorem scan_update_limit_fits_signed_batch (limit : Nat) (bounded : limit ≤ 100000) :
    2 * limit ≤ 2147483647 := by omega

/-- The snapshot reader and the chronological reader select their storage
    sources independently. An unbounded snapshot reads current primary rows
    even when the chronological reader needs earlier revisions. -/
def pointSnapshot {Primary : Type} (current : List (Row Primary))
    (historical : Revision → List (Row Primary)) (upper : Option Revision) :
    List (Row Primary) :=
  upper.elim current historical

def readsPointHistory (upper : Option Revision) (maxVersions : Nat) : Bool :=
  upper.isSome || decide (1 < maxVersions)

theorem unbounded_point_view_with_history {Primary Payload : Type}
    (current : List (Row Primary))
    (historical : Revision → List (Row Primary)) (requested : List Key)
    (accepts : Row Primary → Bool) (project : Primary → Payload)
    (maxVersions : Nat) (multiple : 1 < maxVersions) :
    readsPointHistory none maxVersions = true ∧
    points (pointSnapshot current historical none) requested accepts project =
      points current requested accepts project := by
  simp [readsPointHistory, multiple, pointSnapshot]

theorem bounded_point_view_uses_requested_revision {Primary Payload : Type}
    (current : List (Row Primary)) (historical : Revision → List (Row Primary))
    (upper : Revision) (requested : List Key) (accepts : Row Primary → Bool)
    (project : Primary → Payload) (maxVersions : Nat) :
    readsPointHistory (some upper) maxVersions = true ∧
    points (pointSnapshot current historical (some upper)) requested accepts project =
      points (historical upper) requested accepts project := by
  simp [readsPointHistory, pointSnapshot]

structure SoftDeleteMarker where
  revision : Revision
  isDeleted : Bool
  deriving DecidableEq, Repr

/-- A legacy store may retain its latest marker only in the current table.
    The history lookup returns the latest retained marker at the requested bound. -/
def boundedSoftDeleteMarker (upper : Revision) (current historic : Option SoftDeleteMarker) :
    Option SoftDeleteMarker :=
  match current with
  | some marker => if marker.revision ≤ upper then some marker else historic
  | none => historic

def applySoftDeleteMarker {Payload : Type} (row : Row Payload) (creation : Revision)
    (marker : Option SoftDeleteMarker) : Row Payload × Bool :=
  match marker with
  | some selected => if creation ≤ selected.revision then
      ({ row with revision := max row.revision selected.revision }, selected.isDeleted)
    else (row, false)
  | none => (row, false)

theorem legacy_marker_at_cutoff {Payload : Type} (row : Row Payload)
    (creation : Revision) (marker : SoftDeleteMarker) (historic : Option SoftDeleteMarker)
    (sameLifetime : creation ≤ marker.revision) :
    applySoftDeleteMarker row creation
      (boundedSoftDeleteMarker marker.revision (some marker) historic) =
      ({ row with revision := max row.revision marker.revision }, marker.isDeleted) := by
  simp [boundedSoftDeleteMarker, applySoftDeleteMarker, sameLifetime]

theorem future_marker_uses_history (upper : Revision) (current : SoftDeleteMarker)
    (historic : Option SoftDeleteMarker) (future : upper < current.revision) :
    boundedSoftDeleteMarker upper (some current) historic = historic := by
  simp [boundedSoftDeleteMarker, Nat.not_le.mpr future]

theorem marker_before_creation_ignored {Payload : Type} (row : Row Payload)
    (creation : Revision) (marker : SoftDeleteMarker) (older : marker.revision < creation) :
    applySoftDeleteMarker row creation (some marker) = (row, false) := by
  simp [applySoftDeleteMarker, Nat.not_le.mpr older]

/-- Visit the revision of every visible qualifier before projecting its value. -/
def historicalRow {Primary Payload : Type} (source : Row Primary)
    (qualifierRevisions : List Revision) (project : Primary → Payload) : Row Payload :=
  { source with
    revision := qualifierRevisions.foldl max source.revision
    payload := project source.payload }

theorem historical_revision_independent_of_projection {Primary First Second : Type}
    (source : Row Primary) (qualifierRevisions : List Revision)
    (first : Primary → First) (second : Primary → Second) :
    (historicalRow source qualifierRevisions first).revision =
      (historicalRow source qualifierRevisions second).revision := rfl

theorem singleton_qualifier_preserves_its_revision {Primary Payload : Type}
    (source : Row Primary) (update : Revision) (later : source.revision ≤ update)
    (project : Primary → Payload) :
    (historicalRow source [update] project).revision = update := by
  simp [historicalRow, Nat.max_eq_right later]

private theorem qualifier_revision_fold_bounded
    (qualifiers : List Revision) (initial upper : Revision) (initialBound : initial ≤ upper)
    (visible : ∀ revision ∈ qualifiers, revision ≤ upper) :
    qualifiers.foldl max initial ≤ upper := by
  induction qualifiers generalizing initial with
  | nil => exact initialBound
  | cons first rest ih =>
    exact ih (max initial first)
      (Nat.max_le_of_le_of_le initialBound (visible first (by simp)))
      (fun revision member => visible revision (by simp [member]))

theorem historical_row_revision_bounded {Primary Payload : Type}
    (source : Row Primary) (qualifiers : List Revision) (upper : Revision)
    (creationBound : source.revision ≤ upper)
    (visible : ∀ revision ∈ qualifiers, revision ≤ upper) (project : Primary → Payload) :
    (historicalRow source qualifiers project).revision ≤ upper :=
  qualifier_revision_fold_bounded qualifiers source.revision upper creationBound visible

theorem latest_visible_cell_suffices (creation newest : Revision) (older : List Revision)
    (descending : ∀ revision ∈ older, revision ≤ newest) :
    (newest :: older).foldl max creation = max creation newest := by
  change older.foldl max (max creation newest) = max creation newest
  apply Nat.le_antisymm
  · exact qualifier_revision_fold_bounded older _ _ (Nat.le_refl _)
      (fun revision member => Nat.le_trans (descending revision member) (Nat.le_max_right _ _))
  · induction older generalizing creation newest with
    | nil => exact Nat.le_refl _
    | cons revision rest ih =>
        have dominates := Nat.le_trans (descending revision (by simp)) (Nat.le_max_right creation newest)
        simp only [List.foldl_cons, Nat.max_eq_left dominates]
        exact ih creation newest (fun value member => descending value (List.mem_cons_of_mem _ member))

-- An unselected write can determine the snapshot and opening revision.
example : ([11, 12] : List Revision).foldl max 10 = 12 ∧
    ([11] : List Revision).foldl max 10 = 11 := by decide

structure HistoricalLifetime where
  creation : Revision
  hardDeletedAt : Option Revision
  cellRevisions : List Revision
  replayRevisions : List Revision

def visibleLifetime (cutoff : Revision) (lifetimes : List HistoricalLifetime) :
    Option HistoricalLifetime :=
  lifetimes.find? fun life =>
    life.creation ≤ cutoff && life.hardDeletedAt.all (fun retired => cutoff < retired)

def lifetimeRevisionAt (cutoff : Revision) (life : HistoricalLifetime) : Revision :=
  ((life.cellRevisions ++ life.replayRevisions).filter (· ≤ cutoff)).foldl max life.creation

theorem lifetime_revision_uses_both_sources (cutoff : Revision) (life : HistoricalLifetime) :
    lifetimeRevisionAt cutoff life =
      (life.replayRevisions.filter (· ≤ cutoff)).foldl max
        ((life.cellRevisions.filter (· ≤ cutoff)).foldl max life.creation) := by
  simp [lifetimeRevisionAt, List.foldl_append]

theorem selected_lifetime_revision_bounded (cutoff : Revision) (lifetimes : List HistoricalLifetime)
    (life : HistoricalLifetime) (chosen : visibleLifetime cutoff lifetimes = some life) :
    lifetimeRevisionAt cutoff life ≤ cutoff := by
  have visible := List.find?_some chosen
  have created : life.creation ≤ cutoff := by
    exact of_decide_eq_true (Bool.and_eq_true_iff.mp visible).1
  apply qualifier_revision_fold_bounded _ _ _ created
  intro revision member
  exact of_decide_eq_true (List.mem_filter.mp member).2

private def reusedKeyHistory : List HistoricalLifetime :=
  [⟨5, none, [5, 6, 8], [7]⟩, ⟨1, some 4, [1, 2, 3], []⟩]

private def selectedRevision (cutoff : Revision) : Option Revision :=
  (visibleLifetime cutoff reusedKeyHistory).map (lifetimeRevisionAt cutoff)

example : selectedRevision 2 = some 2 := by decide
example : selectedRevision 4 = none := by decide
example : selectedRevision 6 = some 6 := by decide
example : selectedRevision 7 = some 7 := by decide

def pointCheckpoint (fromRevision : Revision) (upper : Option Revision)
    (rowRevisions deletionRevisions : List Revision) : Revision :=
  responseCheckpoint fromRevision ((rowRevisions ++ deletionRevisions).foldl max 0) upper

theorem bounded_point_checkpoint_uses_observed_revisions
    (fromRevision upper : Revision) (rows deletions : List Revision)
    (previous : fromRevision - 1 ≤ upper)
    (withinCutoff : ∀ revision ∈ rows ++ deletions, revision ≤ upper) :
    pointCheckpoint fromRevision (some upper) rows deletions =
      max (fromRevision - 1) ((rows ++ deletions).foldl max 0) := by
  apply Nat.min_eq_right
  exact Nat.max_le_of_le_of_le previous
    (qualifier_revision_fold_bounded _ _ _ (Nat.zero_le _) withinCutoff)

-- Capping the current record's revision invents a checkpoint in an unwritten gap.
example : pointCheckpoint 0 (some 9) [10] [] = 9 := by decide
example : pointCheckpoint 0 (some 9) [7] [] = 7 := by decide
example : pointCheckpoint 9 (some 9) [] [] = 8 := by decide

private theorem fold_max_keeps_initial (revisions : List Revision) (initial : Revision) :
    initial ≤ revisions.foldl max initial := by
  induction revisions generalizing initial with
  | nil => exact Nat.le_refl _
  | cons revision rest ih =>
    exact Nat.le_trans (Nat.le_max_left _ _) (ih (max initial revision))

private theorem member_le_observed (revisions : List Revision) (initial revision : Revision)
    (included : revision ∈ revisions) : revision ≤ revisions.foldl max initial := by
  induction revisions generalizing initial with
  | nil => simp at included
  | cons next rest ih =>
    rcases List.mem_cons.mp included with rfl | inRest
    · exact Nat.le_trans (Nat.le_max_right _ _) (fold_max_keeps_initial rest _)
    · exact ih (max initial next) inRest

theorem scan_checkpoint_covers_primary_rows
    (fromRevision cutoff row : Revision) (primaryRows reportedDeletes : List Revision)
    (included : row ∈ primaryRows) (visible : row ≤ cutoff) :
    row ≤ pointCheckpoint fromRevision (some cutoff) primaryRows reportedDeletes := by
  apply Nat.le_min.mpr
  exact ⟨visible, Nat.le_trans (member_le_observed _ 0 row (List.mem_append_left _ included))
    (Nat.le_max_right _ _)⟩

-- A deletion can take the only chronological slot while the separate primary
-- snapshot still supplies a newer row.
example : pointCheckpoint 4 (some 9) [] [4] = 4 := by decide
example : pointCheckpoint 4 (some 9) [7] [4] = 7 := by decide

inductive Removal
  | membership
  | deleted (revision : Revision)

def classifySoftDeparture (filterSoftDeleted : Bool) (fromRevision cutoff : Revision)
    (visibleMarker : Option SoftDeleteMarker) : Removal :=
  match visibleMarker with
  | some marker =>
      if filterSoftDeleted && marker.isDeleted &&
          decide (fromRevision ≤ marker.revision ∧ marker.revision ≤ cutoff) then
        .deleted marker.revision
      else .membership
  | none => .membership

theorem included_soft_deleted_rows_depart_by_membership
    (fromRevision cutoff : Revision) (marker : Option SoftDeleteMarker) :
    classifySoftDeparture false fromRevision cutoff marker = .membership := by
  cases marker <;> simp [classifySoftDeparture]

theorem future_soft_delete_does_not_explain_departure
    (fromRevision cutoff : Revision) (marker : SoftDeleteMarker) (future : cutoff < marker.revision) :
    classifySoftDeparture true fromRevision cutoff (some marker) = .membership := by
  simp [classifySoftDeparture, Nat.not_le_of_gt future]

theorem excluded_soft_delete_keeps_its_revision
    (fromRevision cutoff : Revision) (marker : SoftDeleteMarker)
    (deleted : marker.isDeleted = true) (lower : fromRevision ≤ marker.revision)
    (upper : marker.revision ≤ cutoff) :
    classifySoftDeparture true fromRevision cutoff (some marker) = .deleted marker.revision := by
  simp [classifySoftDeparture, deleted, lower, upper]

def removalRevision (checkpoint : Revision) : Removal → Revision
  | .membership => checkpoint
  | .deleted revision => revision

theorem removal_revisions (checkpoint : Revision) (removals : List Removal) :
    (removals.map (removalRevision checkpoint)).length = removals.length ∧
    removalRevision checkpoint .membership = checkpoint ∧
    ∀ revision, removalRevision checkpoint (.deleted revision) = revision := by
  simp [removalRevision]

/-- Observing the same primary and deletion revisions in a different entry
    order cannot change the checkpoint stamped on a view-only removal. -/
theorem membership_revision_order_independent
    (fromRevision : Revision) (upper : Option Revision) (first second : List Revision)
    (sameRevisions : first.Perm second) :
    removalRevision (responseCheckpoint fromRevision (first.foldl max 0) upper) .membership =
      removalRevision (responseCheckpoint fromRevision (second.foldl max 0) upper) .membership := by
  have observed := sameRevisions.foldl_eq' (f := max) (fun x _ y _ z => Nat.max_right_comm z x y) 0
  simp [observed]

/-- A move that uses its final position before the entering row has been inserted. -/
def applyMove {RowT : Type} [DecidableEq RowT] (cache : List RowT)
    (row : RowT) (index : Nat) : Option (List RowT) := do
  let oldIndex ← cache.idxOf? row
  applyEdit (cache.eraseIdx oldIndex) (.insert index row)

example : applyMove [1, 3, 4] 1 3 = none := by decide
example : replay [1, 2, 3, 4] (plan [1, 2, 3, 4] [4, 3, 5, 1]) = some [4, 3, 5, 1] := by decide
example : replay ([1] : List Nat) (plan [1] [2, 1, 2]) = some [2, 1, 2] := by decide
example : replay [3, 1] (insertMissing (· != 2) 0 [1, 2, 3]) = some [3, 2, 1] := by decide

private def primaryAfterDelete : List (Row Nat) := [⟨2, 1, 10, 2⟩, ⟨3, 1, 11, 3⟩]

-- Taking the limit over deleted and live keys together drops a legitimate refill.
example : (([1, 2, 3] : List Key).take 2).filter (· != 1) = [2] := by decide
example : (scan primaryAfterDelete (fun _ => true) (fun a b => a.key ≤ b.key) 2 id).map Row.key =
    [2, 3] := by
  unfold scan
  rw [List.mergeSort_of_pairwise]
  · rfl
  · simp [primaryAfterDelete]

private def cachedProjection : Row (List Nat) := ⟨1, 1, 10, [1, 2]⟩
private def currentProjection : Row (List Nat) := ⟨1, 1, 12, [1]⟩

-- Replaying only an edit of an unselected field cannot recover the dropped list
-- member. Replaying only the earlier selected edit leaves a stale row revision.
example : { cachedProjection with revision := 12 } ≠ currentProjection := by decide
example : { cachedProjection with revision := 11, payload := [1] } ≠ currentProjection := by decide
example : replaceRow currentProjection cachedProjection = currentProjection := by decide

private def creationFields : List Nat × Nat := ([1], 1)
private def offlineEdits : List ((List Nat × Nat) → (List Nat × Nat)) :=
  [fun fields => ([2], fields.2), fun fields => (fields.1, 3)]

-- Even a correctly positioned creation and latest change can omit an earlier field edit.
example : (offlineEdits.drop 1).foldl (fun fields edit => edit fields) creationFields ≠
    offlineEdits.foldl (fun fields edit => edit fields) creationFields := by decide

/-- Refill rows may have a newer lifetime, but a known hard deletion excludes its old one. -/
def refillIdentityAllowed (delivered : List Key) (deletions : List (Key × Revision))
    (key : Key) (created : Revision) : Prop :=
  key ∉ delivered ∧ ∀ deletion ∈ deletions, deletion.1 = key → deletion.2 < created

theorem deleted_lifetime_cannot_refill (delivered : List Key) (deletions : List (Key × Revision))
    (key : Key) (created deleted : Revision) (known : (key, deleted) ∈ deletions)
    (old : created ≤ deleted) : ¬ refillIdentityAllowed delivered deletions key created := by
  intro accepted
  exact Nat.not_lt_of_ge old (accepted.2 (key, deleted) known rfl)

theorem delivered_key_cannot_refill (delivered : List Key) (deletions : List (Key × Revision))
    (key : Key) (created : Revision) (seen : key ∈ delivered) :
    ¬ refillIdentityAllowed delivered deletions key created :=
  fun accepted => accepted.1 seen

/-- An entry carries a row or refers to a chronological addition. Full row equality
    includes the lifetime metadata, projection, and effective record revision. -/
inductive WireViewRow (RowT : Type) where
  | inline (row : RowT)
  | shared (index : Nat)

def encodeViewRow {RowT : Type} (samePayload : RowT → RowT → Bool)
    (events : List (Option RowT)) (row : RowT) (candidate : Nat) : WireViewRow RowT :=
  match events[candidate]?.join with
  | some existing => if samePayload existing row then .shared candidate else .inline row
  | none => .inline row

def expandViewRow {RowT : Type} (events : List (Option RowT)) : WireViewRow RowT → Option RowT
  | .inline row => some row
  | .shared index => events[index]?.join

theorem expand_encoded_view_row {RowT : Type} (samePayload : RowT → RowT → Bool)
    (sound : ∀ a b, samePayload a b = true → a = b)
    (events : List (Option RowT)) (row : RowT) (candidate : Nat) :
    expandViewRow events (encodeViewRow samePayload events row candidate) = some row := by
  cases available : events[candidate]?.join with
  | none => simp [encodeViewRow, expandViewRow, available]
  | some existing =>
    cases compared : samePayload existing row with
    | false => simp [encodeViewRow, expandViewRow, available, compared]
    | true =>
      simp only [encodeViewRow, available, compared, ite_true, expandViewRow]
      exact congrArg some (sound _ _ compared)

theorem wire_view_preserves_order_and_occurrences {RowT : Type} (samePayload : RowT → RowT → Bool)
    (sound : ∀ a b, samePayload a b = true → a = b)
    (events : List (Option RowT)) (layout : List (RowT × Nat)) :
    (layout.map fun entry => expandViewRow events (encodeViewRow samePayload events entry.1 entry.2)) =
      layout.map (fun entry => some entry.1) := by
  simp [expand_encoded_view_row samePayload sound]

-- Equal under a coarse numeric comparison, distinct under the wire representation.
example :
    let events : List (Option (Nat × Nat)) := [some (1, 1)]
    let sameClass : Nat × Nat → Nat × Nat → Bool := fun a b => a.1 == b.1
    expandViewRow events (encodeViewRow sameClass events (1, 2) 0) = some (1, 1) := by
  rfl

/-- Enumerate the schedules for three independent reconnect edit groups. -/
def reconnectEditOrders : List (List Nat) :=
  let labels := [0, 1, 2]
  labels.flatMap fun first =>
    let remaining := labels.erase first
    remaining.flatMap fun second =>
      (remaining.erase second).map fun third => [first, second, third]

theorem reconnect_edit_orders_complete (order : List Nat) :
    order ∈ reconnectEditOrders ↔ order.Perm [0, 1, 2] := by
  constructor
  · intro generated
    have sound : ∀ candidate ∈ reconnectEditOrders, List.Perm candidate [0, 1, 2] := by decide
    exact sound order generated
  · intro permutation
    have length : order.length = 3 := permutation.length_eq
    rw [List.eq_getElem_of_length_eq_three order length] at permutation ⊢
    obtain ⟨firstPresent, afterFirst⟩ := List.cons_perm_iff_perm_erase.mp permutation
    obtain ⟨secondPresent, afterSecond⟩ := List.cons_perm_iff_perm_erase.mp afterFirst
    obtain ⟨thirdPresent, _⟩ := List.cons_perm_iff_perm_erase.mp afterSecond
    exact List.mem_flatMap.mpr ⟨_, firstPresent, List.mem_flatMap.mpr
      ⟨_, secondPresent, List.mem_map.mpr ⟨_, thirdPresent, rfl⟩⟩⟩

theorem reconnect_edit_orders_distinct :
    reconnectEditOrders.length = 6 ∧ reconnectEditOrders.Nodup ∧
      ∀ order ∈ reconnectEditOrders, List.Nodup order := by decide

inductive OrderedDeparture
  | hardDelete (revision : Revision)
  | softDelete (revision : Revision)
  | membership (checkpoint : Revision)

def orderedDeparture (checkpoint : Revision) (hard soft : Option Revision) : OrderedDeparture :=
  match hard, soft with
  | some revision, _ => .hardDelete revision
  | none, some revision => .softDelete revision
  | none, none => .membership checkpoint

theorem ordered_departure_preserves_source_revision (checkpoint revision : Revision)
    (soft : Option Revision) :
    orderedDeparture checkpoint (some revision) soft = .hardDelete revision ∧
    orderedDeparture checkpoint none (some revision) = .softDelete revision ∧
    orderedDeparture checkpoint none none = .membership checkpoint := by
  exact ⟨rfl, rfl, rfl⟩

inductive ReconnectFrame
  | header (keys : List Key) (revision : Revision)
  | reset (revision : Revision) (hasRows : Bool)
  | deletion (key : Key) (revision : Revision)
  | row (key : Key) (index : Nat) (revision : Revision) (recordRevision : Option Revision)
  | legacy (key : Key) (index : Nat) (revision : Revision)
  deriving DecidableEq

structure ReconnectOpening where
  checkpoint : Revision
  awaitingPointReset : Bool
  keys : Option (List Key) := none
  nextIndex : Nat := 0

def ReconnectOpening.complete (state : ReconnectOpening) : Bool :=
  !state.awaitingPointReset && state.keys.any (fun keys => keys.length == state.nextIndex)

def ReconnectOpening.step (state : ReconnectOpening) (input : ReconnectFrame) :
    Option (ReconnectOpening × List ReconnectFrame) :=
  match state.keys with
  | none => match input with
    | .header keys revision =>
      let checkpoint := max state.checkpoint revision
      let header := ReconnectFrame.header keys checkpoint
      some ({ state with checkpoint, keys := some keys },
        if state.awaitingPointReset then [header] else [header, .reset checkpoint false])
    | _ => none
  | some keys =>
    if state.awaitingPointReset then
      match input with
      | .deletion .. => some (state, [input])
      | .reset revision hasRows =>
        some ({ state with awaitingPointReset := false, nextIndex := if hasRows then keys.length else 0 },
          [.reset (max state.checkpoint revision) hasRows])
      | _ => some ({ state with awaitingPointReset := false, nextIndex := keys.length }, [input])
    else
      match input with
      | .row key index revision recordRevision =>
        if index = state.nextIndex ∧ keys[index]? = some key then
          let envelope := raiseSnapshotCheckpoint state.checkpoint ⟨revision, recordRevision⟩
          some ({ state with nextIndex := index + 1 }, [.row key index envelope.eventRevision envelope.recordRevision])
        else none
      | _ => none

theorem reconnect_rejects_wrong_occurrence (state : ReconnectOpening) (keys : List Key)
    (key : Key) (index : Nat) (revision : Revision) (recordRevision : Option Revision)
    (declared : state.keys = some keys) (rowsPhase : state.awaitingPointReset = false)
    (wrong : ¬ (index = state.nextIndex ∧ keys[index]? = some key)) :
    state.step (.row key index revision recordRevision) = none := by
  simp [ReconnectOpening.step, declared, rowsPhase, wrong]

theorem reconnect_accepts_next_occurrence_preserving_revision (state : ReconnectOpening) (keys : List Key)
    (key : Key) (index : Nat) (revision : Revision) (recordRevision : Option Revision)
    (declared : state.keys = some keys) (rowsPhase : state.awaitingPointReset = false)
    (occurrence : index = state.nextIndex ∧ keys[index]? = some key) :
    ∃ next emitted, state.step (.row key index revision recordRevision) =
      some (next, [.row key index emitted.eventRevision emitted.recordRevision]) ∧
      next.nextIndex = index + 1 ∧
      effectiveRecordRevision emitted = effectiveRecordRevision ⟨revision, recordRevision⟩ := by
  rcases occurrence with ⟨rfl, present⟩
  refine ⟨{ state with nextIndex := state.nextIndex + 1 },
    raiseSnapshotCheckpoint state.checkpoint ⟨revision, recordRevision⟩, ?_, rfl, ?_⟩
  · simp [ReconnectOpening.step, declared, rowsPhase, present]
  · exact retry_keeps_snapshot_record_revision ..

end Maryk.OrderedCatchUp
