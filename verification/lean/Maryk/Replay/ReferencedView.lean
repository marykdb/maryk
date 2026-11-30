import Maryk.Replay.SnapshotHandoff

namespace Maryk.ReferencedView

set_option autoImplicit false

structure Reference where
  models : List Nat
  key : Nat
  expected : Nat
  deriving DecidableEq

structure Owner where
  key : Nat
  creation : Nat
  revision : Nat
  fields : List Nat
  follows : List Reference
  deriving DecidableEq

abbrev Read := Nat → Nat → Option Nat

/-- Each intermediate read supplies the key used to read the next model. A missing row ends the path. -/
def follow (read : Read) : List Nat → Nat → Option Nat
  | [], key => some key
  | model :: tail, key => (read model key).bind (follow read tail)

theorem follow_agrees_on_path (before after : Read) (models : List Nat)
    (agree : ∀ model ∈ models, ∀ key, before model key = after model key) (key : Nat) :
    follow before models key = follow after models key := by
  induction models generalizing key with
  | nil => rfl
  | cons head tail ih =>
    simp only [follow, agree head (by simp) key]
    cases after head key with
    | none => rfl
    | some next => exact ih (fun m hm => agree m (by simp [hm])) next

/-- The primary field has a discriminator and a branch value. Storage can
    return the discriminator alone or carry it together with a scalar payload. -/
inductive StoredDiscriminator where
  | discriminator (tag : Nat)
  | taggedScalar (tag : Nat) (payload : String)
  deriving DecidableEq

def encodeDiscriminator (tag : Nat) (payload : Option String) : StoredDiscriminator :=
  match payload with
  | none => .discriminator tag
  | some value => .taggedScalar tag value

def discriminatorOperand : StoredDiscriminator → Nat
  | .discriminator tag | .taggedScalar tag _ => tag

/-- Both lookup paths read at the requested revision. Comparisons on the decoded
    operand agree with comparisons on the discriminator in primary records. -/
theorem referenced_discriminator_matches_primary
    (read : Read) (models : List Nat) (key revision : Nat)
    (primary : Nat → Nat → Option (Nat × Option String)) (test : Option Nat → Bool) :
    test (((follow read models key).bind fun target =>
      (primary target revision).map fun (tag, payload) => encodeDiscriminator tag payload).map discriminatorOperand) =
      test ((follow read models key).bind fun target => (primary target revision).map Prod.fst) := by
  congr 1
  cases follow read models key with
  | none => rfl
  | some target =>
    simp only [Option.bind]
    cases primary target revision with
    | none => rfl
    | some field =>
      rcases field with ⟨tag, payload⟩
      cases payload <;> rfl

-- Previously only the discriminator-only representation compared equal.
example : (some (StoredDiscriminator.taggedScalar 1 "branch")).map discriminatorOperand = some 1 ∧
    some (StoredDiscriminator.taggedScalar 1 "branch") ≠ some (.discriminator 1) := by decide

def matchesOwner (read : Read) (row : Owner) : Bool :=
  row.follows.all fun ref => decide (follow read ref.models ref.key = some ref.expected)

/-- The ordered inputs come from primary owner records. Repeated point
    positions can contain the same owner. Filtering has no dependency on the cache. -/
def primaryView (owners : List Owner) (read : Read) (limit : Nat) : List Owner :=
  (owners.filter (matchesOwner read)).take limit

/-- The owner model is always watched. If the predicate's remaining reads
    all belong to watched models, an unwatched model cannot change the view. -/
theorem unwatched_write_cannot_change_reference_view
    (owners : List Owner) (watch : Nat → Prop) (limit model : Nat)
    (before after : Read)
    (covers : ∀ row ∈ owners, ∀ ref ∈ row.follows, ∀ hop ∈ ref.models, watch hop)
    (unwatched : ¬watch model)
    (sameOutside : ∀ other key, other ≠ model → before other key = after other key) :
    primaryView owners before limit = primaryView owners after limit := by
  unfold primaryView
  congr 1
  apply List.filter_congr
  intro row member
  unfold matchesOwner
  rw [Bool.eq_iff_iff]
  simp only [List.all_eq_true, decide_eq_true_iff]
  have unchanged (ref : Reference) (follows : ref ∈ row.follows) :
      follow before ref.models ref.key = follow after ref.models ref.key :=
    follow_agrees_on_path _ _ _ (fun hop inPath key =>
      sameOutside hop key (fun equal => unwatched (equal ▸ covers row member ref follows hop inPath))) _
  constructor
  · intro accepted ref follows
    rw [← unchanged ref follows]
    exact accepted ref follows
  · intro accepted ref follows
    rw [unchanged ref follows]
    exact accepted ref follows

/-- Update-history windows break revision ties by descending record key. -/
def newestFirst (a b : Owner) : Bool :=
  decide (b.revision < a.revision ∨ (a.revision = b.revision ∧ b.key ≤ a.key))

/-- Reading a complete, ordered current-row index and stopping after the matching limit
    agrees with filtering primary records first, sorting the matches and taking the limit. -/
theorem newest_refresh_matches_primary (index primary : List Owner) (read : Read) (limit : Nat)
    (coverage : index.Perm primary)
    (ordered : index.Pairwise (fun a b => newestFirst a b = true))
    (identity : ∀ a ∈ primary, ∀ b ∈ primary, a.key = b.key → a = b) :
    primaryView index read limit = (((primary.filter (matchesOwner read)).mergeSort newestFirst).take limit) := by
  unfold primaryView
  apply congrArg (List.take limit)
  apply List.Perm.eq_of_pairwise (le := fun a b => newestFirst a b = true)
  · intro a b ha hb ab ba
    have aIn := coverage.subset (List.mem_filter.mp ha).1
    have bIn := (List.mem_filter.mp (List.mem_mergeSort.mp hb)).1
    apply identity a aIn b bIn
    simp only [newestFirst, decide_eq_true_eq] at ab ba
    omega
  · exact ordered.filter _
  · apply List.pairwise_mergeSort
    · intro a b c
      simp only [newestFirst, decide_eq_true_eq]
      omega
    · intro a b
      simp only [newestFirst, Bool.or_eq_true, decide_eq_true_eq]
      omega
  · exact (coverage.filter _).trans (List.mergeSort_perm _ _).symm

/-- The ordinal preserves the order of the whole physical tuple, including its record-key tie breaker. -/
def insideOpeningIndexCut (descending inclusive : Bool) (cut : Option Nat) (ordinal : Nat) : Bool :=
  match cut with
  | none => true
  | some anchor =>
    if descending then
      if inclusive then decide (ordinal ≤ anchor) else decide (ordinal < anchor)
    else if inclusive then decide (anchor ≤ ordinal) else decide (anchor < ordinal)

private theorem seek_matches_filter {Row : Type} (admits : Row → Bool) (rows : List Row)
    (ordered : rows.Pairwise (fun first later => admits first = true → admits later = true)) :
    rows.dropWhile (fun row => !admits row) = rows.filter admits := by
  induction rows with
  | nil => rfl
  | cons row rest ih =>
    obtain ⟨later, tailOrdered⟩ := List.pairwise_cons.mp ordered
    cases accepts : admits row with
    | false => simpa [accepts] using ih tailOrdered
    | true =>
      have tailAccepted : rest.filter admits = rest :=
        List.filter_eq_self.mpr fun candidate present => later candidate present accepts
      simp [accepts, tailAccepted]

/-- Seeking at the stored opening cut gives the same candidates as checking the fixed cut
    on each ordered primary row, even when the original anchor moved or disappeared. -/
theorem frozen_cut_refresh_matches_primary (rows : List Owner) (position : Owner → Nat)
    (descending inclusive : Bool) (cut : Option Nat) (read : Read) (limit : Nat)
    (ordered : rows.Pairwise (fun a b => if descending then position b ≤ position a else position a ≤ position b)) :
    let admits := fun row => insideOpeningIndexCut descending inclusive cut (position row)
    primaryView (rows.dropWhile (fun row => !admits row)) read limit =
      ((rows.filter (fun row => admits row && matchesOwner read row)).take limit) := by
  dsimp only
  rw [seek_matches_filter]
  · simp [primaryView, List.filter_filter, Bool.and_comm]
  · apply ordered.imp
    intro a b order admitted
    cases cut <;> cases descending <;> cases inclusive <;>
      simp [insideOpeningIndexCut] at order admitted ⊢ <;> omega

-- Re-resolving rank 20 at rank 5 admits a row outside the promised window.
example : insideOpeningIndexCut false false (some 20) 10 = false ∧
    insideOpeningIndexCut false false (some 5) 10 = true ∧
    insideOpeningIndexCut false false (some 20) 35 = true := by decide

def remaining (before after : List Owner) : List Owner :=
  before.filter fun row => after.any (fun current => row.key == current.key && row.creation == current.creation)

/-- A replacement of a key can enter the new view only after removing the prior occurrence. -/
theorem same_key_replacement_does_not_retain_prior (prior replacement : Owner)
    (different : prior.creation ≠ replacement.creation) :
    remaining [prior] [replacement] = [] := by
  simp [remaining, different]

/-- The first observed replacement, whether queued or already in the current view,
    bounds which source removal can belong to the cached lifetime. -/
def sourceRemovalFits (cachedRevision queuedCreation snapshotCreation notice : Nat) : Prop :=
  cachedRevision < notice ∧ notice < min queuedCreation snapshotCreation

theorem later_lifetime_removal_cannot_replace_missing_evidence
    (cachedRevision queuedCreation snapshotCreation notice : Nat)
    (replacementAlreadyCreated : queuedCreation ≤ notice) :
    ¬ sourceRemovalFits cachedRevision queuedCreation snapshotCreation notice := by
  intro fits
  exact Nat.not_lt_of_ge replacementAlreadyCreated (Nat.lt_of_lt_of_le fits.2 (Nat.min_le_left _ _))

def appendOrReplace (retained fresh : List Owner) : Option (List Owner) :=
  if retained = fresh.take retained.length then
    OrderedCatchUp.replay retained (OrderedCatchUp.appendEdits retained.length (fresh.drop retained.length))
  else some fresh

theorem refresh_preserves_order_revisions_and_occurrences (retained fresh : List Owner) :
    appendOrReplace retained fresh = some fresh := by
  unfold appendOrReplace
  split
  · rename_i startsWith
    rw [OrderedCatchUp.replay_appendEdits]
    exact congrArg some (calc
      retained ++ fresh.drop retained.length =
          fresh.take retained.length ++ fresh.drop retained.length :=
        congrArg (· ++ fresh.drop retained.length) startsWith
      _ = fresh := List.take_append_drop _ _)
  · rfl

theorem every_incremental_refresh_prefix_applies (retained fresh : List Owner)
    (first rest : List (OrderedCatchUp.Edit Owner))
    (startsWith : retained = fresh.take retained.length)
    (events : OrderedCatchUp.appendEdits retained.length (fresh.drop retained.length) = first ++ rest) :
    ∃ cache, OrderedCatchUp.replay retained first = some cache := by
  apply OrderedCatchUp.successful_replay_has_safe_prefix retained fresh first rest
  have success := refresh_preserves_order_revisions_and_occurrences retained fresh
  rw [appendOrReplace, ite_eq_left startsWith, events] at success
  exact success

private def linked : Owner := ⟨1, 1, 5, [10], [⟨[2], 4, 7⟩]⟩
private def refill : Owner := ⟨2, 2, 6, [20], []⟩
private def targets (value : Nat) : Read := fun model key =>
  if model = 2 ∧ key = 4 then some value else none

-- A target-only commit changes the bounded owner query and clears every
-- requested occurrence. Watching just the owner model misses that commit.
example : primaryView [linked, linked, refill] (targets 7) 2 = [linked, linked] ∧
    primaryView [linked, linked, refill] (targets 8) 2 = [refill] ∧
    remaining [linked, linked] [refill] = [] ∧
    appendOrReplace [] [refill] = some [refill] := by decide

-- Retargeting the middle record changes the result with both destination rows untouched.
private def route (destination : Nat) : Read := fun model key =>
  match model, key with
  | 2, 4 => some destination
  | 3, 5 => some 7
  | 3, 6 => some 8
  | _, _ => none

example : follow (route 5) [2, 3] 4 = some 7 ∧ follow (route 6) [2, 3] 4 = some 8 ∧
    follow (route 9) [2, 3] 4 = none := by decide

/-- A refresh reads the rows and any logical revision frontier at the same
    storage snapshot. Local-only engines can omit the extra frontier with zero. -/
structure RefreshSnapshot where
  boundary : SnapshotHandoff.BoundaryEvidence
  rows : List Owner
  logicalUpperBound : OrderedCatchUp.Revision

structure RefreshNotice (Evidence : Type) where
  boundary : SnapshotHandoff.BoundaryEvidence
  revision : OrderedCatchUp.Revision
  evidence : Evidence

def coveredBy {Evidence : Type} (snapshot : RefreshSnapshot) (notice : RefreshNotice Evidence) : Bool :=
  SnapshotHandoff.includedInSnapshot notice.boundary snapshot.boundary

def coveredNotices {Evidence : Type} (snapshot : RefreshSnapshot) (arrivals : List (RefreshNotice Evidence)) :
    List (RefreshNotice Evidence) :=
  arrivals.filter (coveredBy snapshot)

def futureNotices {Evidence : Type} (snapshot : RefreshSnapshot) (arrivals : List (RefreshNotice Evidence)) :
    List (RefreshNotice Evidence) :=
  arrivals.filter fun notice => !(coveredBy snapshot notice)

def refreshCheckpoint {Evidence : Type} (previous : OrderedCatchUp.Revision) (snapshot : RefreshSnapshot)
    (covered : List (RefreshNotice Evidence)) : OrderedCatchUp.Revision :=
  let visible := snapshot.rows.foldl (fun revision row => max revision row.revision)
    (max previous snapshot.logicalUpperBound)
  covered.foldl (fun revision notice => max revision notice.revision) visible

/-- The publisher can fail on ambiguous removal provenance. Both its decision
    and its checkpoint depend only on the pinned rows and covered notices. -/
def publishRefresh {Evidence Packet : Type} (snapshot : RefreshSnapshot) (previous : OrderedCatchUp.Revision)
    (publish : List Owner → OrderedCatchUp.Revision → List (RefreshNotice Evidence) → Option Packet)
    (arrivals : List (RefreshNotice Evidence)) : Option Packet × List (RefreshNotice Evidence) :=
  let covered := coveredNotices snapshot arrivals
  (publish snapshot.rows (refreshCheckpoint previous snapshot covered) covered, futureNotices snapshot arrivals)

/-- Any interleavings with the same covered subsequence produce the same
    publication, even with different later payloads, logical revisions and
    arrival positions. Each retains its own later subsequence in arrival order. -/
theorem future_evidence_does_not_change_publication {Evidence Packet : Type}
    (snapshot : RefreshSnapshot) (previous : OrderedCatchUp.Revision)
    (publish : List Owner → OrderedCatchUp.Revision → List (RefreshNotice Evidence) → Option Packet)
    (left right : List (RefreshNotice Evidence))
    (sameCovered : left.filter (coveredBy snapshot) = right.filter (coveredBy snapshot)) :
    (publishRefresh snapshot previous publish left).1 = (publishRefresh snapshot previous publish right).1 ∧
    (publishRefresh snapshot previous publish left).2 = left.filter (fun n => !(coveredBy snapshot n)) ∧
    (publishRefresh snapshot previous publish right).2 = right.filter (fun n => !(coveredBy snapshot n)) := by
  simp [publishRefresh, coveredNotices, futureNotices, sameCovered]

private theorem revision_floor_le_fold {Entry : Type} (entries : List Entry) (revision : Entry → Nat) (floor : Nat) :
    floor ≤ entries.foldl (fun checkpoint entry => max checkpoint (revision entry)) floor := by
  induction entries generalizing floor with
  | nil => exact Nat.le_refl _
  | cons entry rest ih => exact Nat.le_trans (Nat.le_max_left ..) (ih (max floor (revision entry)))

/-- The backend frontier must come from the pinned rows' snapshot and cover
    every participating model's logical revision through that boundary.
    An included target's notice need not have arrived for its revision to
    bound a published membership checkpoint. -/
theorem covered_target_revision_bounded_by_frontier {Evidence : Type}
    (snapshot : RefreshSnapshot) (previous : OrderedCatchUp.Revision)
    (committed arrivals : List (RefreshNotice Evidence)) (target : RefreshNotice Evidence)
    (frontier : ∀ notice ∈ committed, coveredBy snapshot notice = true →
      notice.revision ≤ snapshot.logicalUpperBound)
    (targetCommitted : target ∈ committed) (targetCovered : coveredBy snapshot target = true)
    (_unseen : target ∉ arrivals) :
    target.revision ≤ refreshCheckpoint previous snapshot (coveredNotices snapshot arrivals) := by
  exact Nat.le_trans (frontier target targetCommitted targetCovered)
    (Nat.le_trans (Nat.le_max_right ..)
      (Nat.le_trans (revision_floor_le_fold snapshot.rows Owner.revision _)
        (revision_floor_le_fold (coveredNotices snapshot arrivals) RefreshNotice.revision _)))

private def nativeNotice (arrival position revision evidence : Nat) : RefreshNotice Nat :=
  ⟨⟨arrival, some ⟨position⟩⟩, revision, evidence⟩

private def emitRevisions (_ : List Owner) (checkpoint : Nat) (covered : List (RefreshNotice Nat)) :
    Option (Nat × List Nat) :=
  some (checkpoint, covered.map (·.evidence))

-- Under-stamp: read position 20 already includes the target's late notice
-- at logical revision 30. The trigger and remaining row alone give revision 11.
private def targetSnapshot : RefreshSnapshot := ⟨⟨50, some ⟨20⟩⟩, [refill], 30⟩
private def trigger : RefreshNotice Nat := nativeNotice 49 18 11 1
private def unseenTarget : RefreshNotice Nat := nativeNotice 60 20 30 2

example : coveredBy targetSnapshot unseenTarget = true ∧
    (publishRefresh targetSnapshot 9 emitRevisions [trigger]).1 = some (30, [1]) ∧
    (publishRefresh { targetSnapshot with logicalUpperBound := 0 } 9 emitRevisions [trigger]).1 =
      some (11, [1]) := by decide

-- Over-stamp: a future delete has a higher logical revision and an earlier
-- local arrival, while another future notice has a lower logical revision.
-- Only native positions decide coverage; both future notices keep arrival order.
private def futureDelete : RefreshNotice Nat := nativeNotice 48 21 99 3
private def futureLowRevision : RefreshNotice Nat := nativeNotice 49 22 4 4

example :
    (publishRefresh targetSnapshot 9 emitRevisions [futureDelete, trigger, futureLowRevision, unseenTarget]).1 =
      some (30, [1, 2]) ∧
    ((publishRefresh targetSnapshot 9 emitRevisions [futureDelete, trigger, futureLowRevision, unseenTarget]).2.map
      (·.evidence)) = [3, 4] ∧
    refreshCheckpoint 9 targetSnapshot [futureDelete, trigger, futureLowRevision, unseenTarget] = 99 := by decide

end Maryk.ReferencedView
