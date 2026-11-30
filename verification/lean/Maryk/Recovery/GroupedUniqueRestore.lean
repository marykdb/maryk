import Maryk.Indexes.UniqueIndex

namespace Maryk.GroupedUniqueRestore

open UniqueIndex OrderedCatchUp

set_option autoImplicit false

/-!
For one model, qualifier, and encoded unique value, `before` and `after`
describe the participating rows and `unaffected` describes the remaining rows.
The release and acquire lists must come from those snapshots. The model assumes
atomic staging and publication by the backend.
-/

private theorem claims_append (v : UniqueValue) (rows tail : List PrimaryRow) :
    claims v (rows ++ tail) = claims v rows ++ claims v tail := by
  induction rows with
  | nil => rfl
  | cons row rows ih =>
    by_cases hit : row.visible && row.value == some v <;> simp [claims, hit, ih]

def acquireGroup : List Owner → Option Owner → Option (Option Owner)
  | [], slot => some slot
  | owner :: rest, slot => (acquireClaim owner slot).bind (acquireGroup rest)

/-- When the committed slot agrees with the primary, releasing precisely the
changing owners leaves the foreign owner's slot intact. -/
private theorem release_group_keeps_unaffected_claim (old keep : List Owner) (valid : (old ++ keep).length ≤ 1) :
    old.foldl (fun slot owner => releaseClaim owner slot) (old ++ keep).head? = keep.head? := by
  cases old with
  | nil => rfl
  | cons owner rest =>
    simp only [List.length_append, List.length_cons] at valid
    have restEmpty : rest = [] := List.length_eq_zero_iff.mp (by omega)
    have keepEmpty : keep = [] := List.length_eq_zero_iff.mp (by omega)
    subst rest
    subst keep
    simp [releaseClaim]

private theorem acquire_group_rejects_duplicate_claims (add keep : List Owner) (valid : keep.length ≤ 1) :
    acquireGroup add keep.head? =
      if (add ++ keep).length ≤ 1 then some (add ++ keep).head? else none := by
  cases add with
  | nil => simp [acquireGroup, valid]
  | cons owner rest =>
    cases keep with
    | nil =>
      cases rest with
      | nil => simp [acquireGroup, acquireClaim]
      | cons next rest => simp [acquireGroup, acquireClaim]
    | cons foreign keep => simp [acquireGroup, acquireClaim]

private theorem eq_of_single_claim_perm {l r : List Owner} (perm : l.Perm r)
    (valid : r.length ≤ 1) : l = r := by
  cases r with
  | nil => simpa using perm
  | cons owner rest =>
    have restEmpty : rest = [] := List.length_eq_zero_iff.mp (by
      simp only [List.length_cons] at valid
      omega)
    subst rest
    simpa using perm

/-- At each value, independently ordered release and acquire phases implement
replacement of the participating primary rows. A duplicate final claim
(including collision with an unaffected row) rejects the group. -/
theorem grouped_claims_match_final_primary (v : UniqueValue)
    (before after unaffected : List PrimaryRow) (releaseOrder acquireOrder : List Owner)
    (releases : releaseOrder.Perm (claims v before))
    (acquires : acquireOrder.Perm (claims v after))
    (initialValid : (claims v (before ++ unaffected)).length ≤ 1) :
    acquireGroup acquireOrder
      (releaseOrder.foldl (fun slot owner => releaseClaim owner slot)
        (uniqueOwner v (before ++ unaffected))) =
      if (claims v (after ++ unaffected)).length ≤ 1
      then some (uniqueOwner v (after ++ unaffected)) else none := by
  simp only [uniqueOwner, claims_append] at *
  have lengthBound := initialValid
  simp only [List.length_append] at lengthBound
  have releaseEq := eq_of_single_claim_perm releases (by omega)
  subst releaseOrder
  rw [release_group_keeps_unaffected_claim _ _ initialValid, acquire_group_rejects_duplicate_claims _ _ (by omega)]
  by_cases valid : ((claims v after) ++ claims v unaffected).length ≤ 1
  · have bounded := valid
    simp only [List.length_append] at bounded
    rw [eq_of_single_claim_perm acquires (by omega)]
  · have lengthEq := acquires.length_eq
    simp only [List.length_append] at valid ⊢
    simp [lengthEq, valid]

/-- Assume the backend atomically publishes the staged primary and the effective
final owner marker at the same source revision. An intermediate release cannot
shadow that marker. Older cuts use the existing history, and the new revision
is inclusive. -/
theorem committed_group_marker_matches_primary_at_every_cut (v : UniqueValue)
    (before after unaffected : List PrimaryRow) (releaseOrder acquireOrder : List Owner)
    (releases : releaseOrder.Perm (claims v before))
    (acquires : acquireOrder.Perm (claims v after))
    (initialValid : (claims v (before ++ unaffected)).length ≤ 1)
    (installed : Option Owner)
    (committed : acquireGroup acquireOrder
      (releaseOrder.foldl (fun slot owner => releaseClaim owner slot)
        (uniqueOwner v (before ++ unaffected))) = some installed)
    (revision bound : Revision) (past : List OwnerMarker) (snapshots : List PrimarySnapshot)
    (priorAgreement : lookupHistory past bound = ownerAt v snapshots bound) :
    lookupHistory (⟨revision, installed⟩ :: past) bound =
      ownerAt v (⟨revision, after ++ unaffected⟩ :: snapshots) bound := by
  have result := grouped_claims_match_final_primary v before after unaffected
    releaseOrder acquireOrder releases acquires initialValid
  rw [committed] at result
  split at result
  · have finalOwner := Option.some.inj result
    by_cases visible : revision ≤ bound
    · simpa [lookupHistory, ownerAt, visible] using finalOwner
    · simpa [lookupHistory, ownerAt, visible] using priorAgreement
  · contradiction

structure OwnershipInterval where
  start : Nat
  stop : Option Nat

def beforeStop (version : Nat) : Option Nat → Prop
  | none => True
  | some stop => version < stop

def ownsAt (interval : OwnershipInterval) (version : Nat) : Prop :=
  interval.start ≤ version ∧ beforeStop version interval.stop

private theorem beforeStop_of_le {version later : Nat} {stop : Option Nat}
    (order : version ≤ later) (visible : beforeStop later stop) : beforeStop version stop := by
  cases stop with
  | none => trivial
  | some stop => exact Nat.lt_of_le_of_lt order visible

private theorem max_before_stop (first second : Nat) (stop : Option Nat) :
    beforeStop (max first second) stop ↔ beforeStop first stop ∧ beforeStop second stop := by
  cases stop <;> simp [beforeStop, Nat.max_lt]

/-- The merge compares both histories, with an exclusive release revision.
    The owner's presence at the current revision alone cannot establish this. -/
theorem intervals_overlap_iff (source target : OwnershipInterval)
    (sourceNonempty : beforeStop source.start source.stop)
    (targetNonempty : beforeStop target.start target.stop) :
    (∃ version, ownsAt source version ∧ ownsAt target version) ↔
      beforeStop source.start target.stop ∧ beforeStop target.start source.stop := by
  constructor
  · rintro ⟨version, sourceOwns, targetOwns⟩
    exact ⟨beforeStop_of_le sourceOwns.1 targetOwns.2, beforeStop_of_le targetOwns.1 sourceOwns.2⟩
  · rintro ⟨beforeTarget, beforeSource⟩
    refine ⟨max source.start target.start, ⟨Nat.le_max_left .., ?_⟩, ⟨Nat.le_max_right .., ?_⟩⟩
    · exact (max_before_stop ..).mpr ⟨sourceNonempty, beforeSource⟩
    · exact (max_before_stop ..).mpr ⟨beforeTarget, targetNonempty⟩

/-- If any earlier disjoint interval overlaps, the last interval whose start
    lies before the target's stop also overlaps. -/
theorem last_candidate_covers_earlier_overlap (earlier last target : OwnershipInterval)
    (earlierStop : Nat) (closed : earlier.stop = some earlierStop)
    (ordered : earlierStop ≤ last.start)
    (lastStartsBeforeStop : beforeStop last.start target.stop)
    (lastNonempty : beforeStop last.start last.stop)
    (targetNonempty : beforeStop target.start target.stop)
    (earlierOverlap : ∃ version, ownsAt earlier version ∧ ownsAt target version) :
    ∃ version, ownsAt last version ∧ ownsAt target version := by
  obtain ⟨version, heldEarlier, heldTarget⟩ := earlierOverlap
  have beforeEarlierStop : version < earlierStop := by simpa [ownsAt, closed, beforeStop] using heldEarlier.2
  have targetStartsBeforeLast : target.start ≤ last.start :=
    Nat.le_trans heldTarget.1 (Nat.le_trans (Nat.le_of_lt beforeEarlierStop) ordered)
  exact (intervals_overlap_iff last target lastNonempty targetNonempty).mpr
    ⟨lastStartsBeforeStop, beforeStop_of_le targetStartsBeforeLast lastNonempty⟩

theorem release_at_cutover_has_no_shared_owner (old new : OwnershipInterval)
    (cutover : Nat) (release : old.stop = some cutover) (acquire : cutover ≤ new.start) :
    ¬ ∃ version, ownsAt old version ∧ ownsAt new version := by
  rintro ⟨version, oldOwns, newOwns⟩
  have ended : version < cutover := by simpa [ownsAt, release, beforeStop] using oldOwns.2
  exact Nat.not_lt_of_ge (Nat.le_trans acquire newOwns.1) ended

/-- A physically installed current claim remains in the live index up to
    its first incoming group, even while replay visits past revisions. -/
theorem installed_claim_conflicts_before_cutover (source : OwnershipInterval) (cutover : Option Nat)
    (sourceNonempty : beforeStop source.start source.stop)
    (startsBeforeCutover : beforeStop source.start cutover) :
    ∃ version, ownsAt source version ∧ ownsAt ⟨0, cutover⟩ version := by
  exact ⟨source.start, ⟨Nat.le_refl _, sourceNonempty⟩, ⟨Nat.zero_le _, startsBeforeCutover⟩⟩

def UniqueHistory (intervals : List OwnershipInterval) : Prop :=
  intervals.Pairwise (fun first second => ¬ ∃ time, ownsAt first time ∧ ownsAt second time)

theorem union_has_unique_history (target source : List OwnershipInterval)
    (targetUnique : UniqueHistory target) (sourceUnique : UniqueHistory source)
    (crossCheck : ∀ old ∈ target, ∀ fresh ∈ source, ¬ ∃ time, ownsAt old time ∧ ownsAt fresh time) :
    UniqueHistory (target ++ source) := by
  exact List.pairwise_append.mpr ⟨targetUnique, sourceUnique, crossCheck⟩

-- The target took ownership after the incoming archive's acquisition and
-- released it before the current revision. Both records still owned it at 25.
example : ownsAt ⟨20, none⟩ 25 ∧ ownsAt ⟨22, some 30⟩ 25 := by
  simp [ownsAt, beforeStop]

example : ¬ ownsAt ⟨22, some 30⟩ 35 := by simp [ownsAt, beforeStop]

end Maryk.GroupedUniqueRestore
