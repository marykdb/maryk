import Maryk.Replay.OrderedCatchUp

namespace Maryk.UniqueIndex

open OrderedCatchUp

set_option autoImplicit false

abbrev UniqueValue := Nat

structure Owner where
  key : Key
  lifetime : Lifetime
  deriving DecidableEq, Repr

structure PrimaryRow where
  owner : Owner
  value : Option UniqueValue
  visible : Bool
  deriving DecidableEq, Repr

def claims (value : UniqueValue) : List PrimaryRow → List Owner
  | [] => []
  | row :: rest =>
    if row.visible && row.value == some value then row.owner :: claims value rest
    else claims value rest

def uniqueOwner (value : UniqueValue) (primary : List PrimaryRow) : Option Owner :=
  (claims value primary).head?

def eraseLifetime (owner : Owner) (primary : List PrimaryRow) : List PrimaryRow :=
  primary.filter fun row => row.owner != owner

def releaseClaim (owner : Owner) (slot : Option Owner) : Option Owner :=
  slot.filter (· != owner)

private theorem surviving_claims (owner : Owner) (value : UniqueValue) (primary : List PrimaryRow) :
    claims value (eraseLifetime owner primary) = (claims value primary).filter (· != owner) := by
  induction primary with
  | nil => rfl
  | cons row rest ih =>
    change claims value ((row :: rest).filter fun row => row.owner != owner) =
      (claims value (row :: rest)).filter (· != owner)
    simp only [eraseLifetime] at ih
    by_cases same : row.owner = owner <;>
      by_cases matching : row.visible && row.value == some value <;>
      simp [claims, same, matching, ih]

private theorem release_single_owner (owner : Owner) (found : List Owner)
    (valid : found.length ≤ 1) :
    (found.filter (· != owner)).head? = releaseClaim owner found.head? := by
  cases found with
  | nil => rfl
  | cons first tail =>
    cases tail with
    | nil => by_cases same : first = owner <;> simp [releaseClaim, Option.filter, same]
    | cons second tail => simp at valid

theorem release_agrees_with_primary (owner : Owner) (value : UniqueValue)
    (primary : List PrimaryRow) (valid : (claims value primary).length ≤ 1) :
    releaseClaim owner (uniqueOwner value primary) =
      uniqueOwner value (eraseLifetime owner primary) := by
  rw [uniqueOwner, uniqueOwner, surviving_claims]
  exact (release_single_owner owner (claims value primary) valid).symm

def hideLifetime (owner : Owner) (primary : List PrimaryRow) : List PrimaryRow :=
  primary.map fun row => if row.owner = owner then { row with visible := false } else row

private theorem hidden_claims_equal_erased_claims (owner : Owner) (value : UniqueValue)
    (primary : List PrimaryRow) :
    claims value (hideLifetime owner primary) = claims value (eraseLifetime owner primary) := by
  induction primary with
  | nil => rfl
  | cons row rest ih =>
    simp only [hideLifetime, eraseLifetime] at ih
    by_cases same : row.owner = owner <;>
      by_cases matchesValue : row.visible && row.value == some value <;>
      simp [hideLifetime, eraseLifetime, claims, same, matchesValue, ih]

theorem soft_delete_release_agrees_with_primary (owner : Owner) (value : UniqueValue)
    (primary : List PrimaryRow) (valid : (claims value primary).length ≤ 1) :
    releaseClaim owner (uniqueOwner value primary) =
      uniqueOwner value (hideLifetime owner primary) := by
  rw [release_agrees_with_primary owner value primary valid, uniqueOwner, uniqueOwner,
    hidden_claims_equal_erased_claims]

def stageVisibility (committed : Bool) (pending : Option Bool) (requested : Bool) : Option Bool :=
  if pending.getD committed = requested then pending else some requested

theorem visibility_fold_uses_the_working_marker (committed : Bool) (pending : Option Bool)
    (markers : List Bool) :
    (markers.foldl (stageVisibility committed) pending).getD committed =
      markers.foldl (fun _ marker => marker) (pending.getD committed) := by
  induction markers generalizing pending with
  | nil => rfl
  | cons marker rest ih =>
    simp only [List.foldl_cons]
    rw [ih]
    unfold stageVisibility
    split
    · rename_i same
      rw [same]
    · rfl

-- The row starts hidden. A transient unhide must not acquire an occupied claim.
-- Testing both writes against the original marker skips the final hide.
example :
    ([true, false].foldl (stageVisibility false) none).getD false = false ∧
      ([true, false].foldl (fun pending marker =>
        if false = marker then pending else some marker) none).getD false = true := by decide

theorem delayed_release_keeps_other_owner (retired replacement : Owner)
    (different : replacement ≠ retired) : releaseClaim retired (some replacement) = some replacement := by
  simp [releaseClaim, different]

def acquireClaim (owner : Owner) (slot : Option Owner) : Option (Option Owner) :=
  if slot.isNone then some (some owner) else none

theorem occupied_slot_rejects_acquire (claimant current : Owner) :
    acquireClaim claimant (some current) = none := rfl

theorem release_then_acquire_matches_primary (value : UniqueValue) (primary : List PrimaryRow)
    (old next : Owner) (valid : (claims value primary).length ≤ 1)
    (claimed : uniqueOwner value primary = some old) :
    releaseClaim old (uniqueOwner value primary) = uniqueOwner value (eraseLifetime old primary) ∧
      acquireClaim next (releaseClaim old (uniqueOwner value primary)) =
        some (uniqueOwner value (⟨next, some value, true⟩ :: eraseLifetime old primary)) := by
  refine ⟨release_agrees_with_primary old value primary valid, ?_⟩
  rw [claimed]
  simp [acquireClaim, releaseClaim, Option.filter, uniqueOwner, claims]

structure PrimarySnapshot where
  revision : Revision
  records : List PrimaryRow

structure OwnerMarker where
  revision : Revision
  owner : Option Owner
  deriving DecidableEq, Repr

def ownerAt (value : UniqueValue) (snapshots : List PrimarySnapshot) (bound : Revision) : Option Owner :=
  (snapshots.find? fun snapshot => snapshot.revision ≤ bound).bind fun snapshot =>
    uniqueOwner value snapshot.records

def rebuildHistory (value : UniqueValue) (snapshots : List PrimarySnapshot) : List OwnerMarker :=
  snapshots.map fun snapshot => ⟨snapshot.revision, uniqueOwner value snapshot.records⟩

def lookupHistory (markers : List OwnerMarker) (bound : Revision) : Option Owner :=
  (markers.find? fun marker => marker.revision ≤ bound).bind OwnerMarker.owner

theorem rebuild_matches_primary (value : UniqueValue) (snapshots : List PrimarySnapshot)
    (bound : Revision) : lookupHistory (rebuildHistory value snapshots) bound = ownerAt value snapshots bound := by
  induction snapshots with
  | nil => rfl
  | cons snapshot rest ih =>
    by_cases atBound : snapshot.revision ≤ bound
    · simp [rebuildHistory, lookupHistory, ownerAt, atBound]
    · simpa [rebuildHistory, lookupHistory, ownerAt, atBound] using ih

def eraseFromIndexHistory (owner : Owner) (markers : List OwnerMarker) : List OwnerMarker :=
  markers.map fun marker => { marker with owner := releaseClaim owner marker.owner }

theorem erase_and_repair_agree_at_every_cutoff (owner : Owner) (value : UniqueValue)
    (snapshots : List PrimarySnapshot)
    (valid : ∀ snapshot ∈ snapshots, (claims value snapshot.records).length ≤ 1)
    (bound : Revision) :
    lookupHistory (eraseFromIndexHistory owner (rebuildHistory value snapshots)) bound =
      ownerAt value (snapshots.map fun snapshot =>
        { snapshot with records := eraseLifetime owner snapshot.records }) bound := by
  have sameRebuild :
      eraseFromIndexHistory owner (rebuildHistory value snapshots) =
        rebuildHistory value (snapshots.map fun snapshot =>
          { snapshot with records := eraseLifetime owner snapshot.records }) := by
    simp only [eraseFromIndexHistory, rebuildHistory, List.map_map, Function.comp_def]
    apply List.map_congr_left
    intro snapshot member
    simp [release_agrees_with_primary owner value snapshot.records (valid snapshot member)]
  rw [sameRebuild, rebuild_matches_primary]

/-- A marker is redundant when the immediately older interval has the same
    owner. Before the first claim the slot is unowned. -/
def compactMarkers : List OwnerMarker → List OwnerMarker
  | [] => []
  | marker :: older =>
    if marker.owner = older.head?.bind OwnerMarker.owner then compactMarkers older
    else marker :: compactMarkers older

theorem compact_markers_preserve_history (markers : List OwnerMarker) (bound : Revision)
    (newestFirst : markers.Pairwise fun newer older => older.revision ≤ newer.revision) :
    lookupHistory (compactMarkers markers) bound = lookupHistory markers bound := by
  induction markers with
  | nil => rfl
  | cons marker older ih =>
    have tailPreserves := ih newestFirst.of_cons
    by_cases redundant : marker.owner = older.head?.bind OwnerMarker.owner
    · rw [compactMarkers, ite_eq_left redundant, tailPreserves]
      by_cases visible : marker.revision ≤ bound
      · have olderImage : lookupHistory older bound = older.head?.bind OwnerMarker.owner := by
          cases older with
          | nil => rfl
          | cons previous rest =>
            have earlier : previous.revision ≤ marker.revision :=
              List.rel_of_pairwise_cons newestFirst (by simp)
            simp [lookupHistory, Nat.le_trans earlier visible]
        rw [olderImage, ← redundant]
        simp [lookupHistory, visible]
      · simp [lookupHistory, visible]
    · by_cases visible : marker.revision ≤ bound
      · simp [compactMarkers, redundant, lookupHistory, visible]
      · simpa [compactMarkers, redundant, lookupHistory, visible] using tailPreserves

theorem compacted_erasure_matches_repaired_primary (owner : Owner) (value : UniqueValue)
    (snapshots : List PrimarySnapshot) (bound : Revision)
    (newestFirst : snapshots.Pairwise fun newer older => older.revision ≤ newer.revision)
    (valid : ∀ snapshot ∈ snapshots, (claims value snapshot.records).length ≤ 1) :
    lookupHistory (compactMarkers (eraseFromIndexHistory owner (rebuildHistory value snapshots))) bound =
      ownerAt value (snapshots.map fun snapshot =>
        { snapshot with records := eraseLifetime owner snapshot.records }) bound := by
  have markerOrder : (eraseFromIndexHistory owner (rebuildHistory value snapshots)).Pairwise
      (fun newer older => older.revision ≤ newer.revision) := by
    simp only [eraseFromIndexHistory, rebuildHistory, List.map_map]
    exact newestFirst.map _ (fun _ _ ordered => ordered)
  rw [compact_markers_preserve_history _ _ markerOrder, erase_and_repair_agree_at_every_cutoff _ _ _ valid]

private def oldOwner : Owner := ⟨1, 1⟩
private def erasedOwner : Owner := ⟨2, 1⟩
private def transfer : List OwnerMarker := [⟨5, some erasedOwner⟩, ⟨1, some oldOwner⟩]

-- A release and a new claim at the same revision collapse to the new claim.
-- Dropping that marker during erasure resurrects the old interval.
example : lookupHistory (transfer.filter (fun marker => marker.owner != some erasedOwner)) 5 =
    some oldOwner := by decide
example : lookupHistory (eraseFromIndexHistory erasedOwner transfer) 5 = none := by decide
example : lookupHistory (eraseFromIndexHistory erasedOwner transfer) 4 = some oldOwner := by decide
example : compactMarkers [⟨8, none⟩, ⟨5, none⟩, ⟨1, some oldOwner⟩] =
    [⟨5, none⟩, ⟨1, some oldOwner⟩] := by decide

end Maryk.UniqueIndex
