import Maryk.Replay.OrderedCatchUp

namespace Maryk.SetIndexHistory

open OrderedCatchUp

set_option autoImplicit false

abbrev Member := Nat

structure Mutation where
  revision : Revision
  member : Member
  present : Bool
  deriving DecidableEq, Repr

abbrev PrimarySet := Member → Bool

/-- Interpret primary writes from oldest to newest, ignoring writes after the read revision. -/
def primaryAt (initial : PrimarySet) (asOf : Revision) : List Mutation → PrimarySet
  | [] => initial
  | mutation :: older =>
    let previous := primaryAt initial asOf older
    if mutation.revision ≤ asOf then
      fun member => if member = mutation.member then mutation.present else previous member
    else previous

structure Marker where
  validFrom : Revision
  indexedMember : Member
  included : Bool
  deriving DecidableEq, Repr

def indexEntry (mutation : Mutation) : Marker :=
  ⟨mutation.revision, mutation.member, mutation.present⟩

/-- Lookup in the index's newest-first entries. A deletion is an explicit absent marker. -/
def indexedAt (baseline : PrimarySet) (index : List Marker) (asOf : Revision) (member : Member) : Bool :=
  (index.find? fun row => row.indexedMember == member && row.validFrom ≤ asOf).elim
    (baseline member) Marker.included

theorem matches_primary (initial : PrimarySet) (history : List Mutation)
    (asOf : Revision) (member : Member) :
    indexedAt initial (history.map indexEntry) asOf member = primaryAt initial asOf history member := by
  induction history with
  | nil => rfl
  | cons mutation older ih =>
    by_cases hv : mutation.revision ≤ asOf
    · by_cases hm : member = mutation.member
      · simp [indexedAt, primaryAt, indexEntry, hv, hm]
      · simpa [indexedAt, primaryAt, indexEntry, hv, Ne.symm hm, hm] using ih
    · simpa [indexedAt, primaryAt, indexEntry, hv] using ih

def applyIndexMutation (index : List Marker) (mutation : Mutation) : List Marker :=
  indexEntry mutation :: index

theorem update_preserves_rebuild (history : List Mutation) (index : List Marker)
    (next : Mutation) (consistent : index = history.map indexEntry) :
    applyIndexMutation index next = (next :: history).map indexEntry := by
  simp [applyIndexMutation, consistent]

/-- A primary snapshot contains the fully materialized set at one revision. -/
structure SetSnapshot where
  revision : Revision
  members : PrimarySet

def snapshotAt (initial : PrimarySet) (history : List SetSnapshot)
    (asOf : Revision) (member : Member) : Bool :=
  (history.find? fun snapshot => decide (snapshot.revision ≤ asOf)).elim
    (initial member) fun snapshot => snapshot.members member

def previousMembership (initial : PrimarySet) (history : List SetSnapshot) (member : Member) : Bool :=
  history.head?.elim (initial member) fun snapshot => snapshot.members member

/-- A rebuild publishes each change in membership, including absence, and
    skips snapshots that leave that member unchanged. -/
def rebuildMember (initial : PrimarySet) (member : Member) : List SetSnapshot → List Marker
  | [] => []
  | snapshot :: older =>
    let before := previousMembership initial older member
    let after := snapshot.members member
    let rest := rebuildMember initial member older
    if before = after then rest else ⟨snapshot.revision, member, after⟩ :: rest

theorem rebuild_from_snapshots_matches_primary (initial : PrimarySet) (history : List SetSnapshot)
    (newestFirst : history.Pairwise (fun newer older => older.revision ≤ newer.revision))
    (asOf : Revision) (member : Member) :
    indexedAt initial (rebuildMember initial member history) asOf member =
      snapshotAt initial history asOf member := by
  induction history with
  | nil => rfl
  | cons snapshot older ih =>
    obtain ⟨latest, orderedOlder⟩ := List.pairwise_cons.mp newestFirst
    have agree := ih orderedOlder
    by_cases changed : previousMembership initial older member = snapshot.members member
    · rw [rebuildMember, ite_eq_left changed, agree]
      by_cases visible : snapshot.revision ≤ asOf
      · have previousVisible : snapshotAt initial older asOf member =
            previousMembership initial older member := by
          cases older with
          | nil => rfl
          | cons previous rest =>
            have previousBound := Nat.le_trans (latest previous (by simp)) visible
            simp [snapshotAt, previousMembership, previousBound]
        simpa [snapshotAt, visible, previousVisible, changed] using previousVisible
      · simp [snapshotAt, visible]
    · by_cases visible : snapshot.revision ≤ asOf
      · simp [rebuildMember, changed, indexedAt, snapshotAt, visible]
      · simpa [rebuildMember, changed, indexedAt, snapshotAt, visible] using agree

theorem rebuild_emits_absence (initial : PrimarySet) (member : Member)
    (snapshot : SetSnapshot) (older : List SetSnapshot)
    (wasPresent : previousMembership initial older member = true)
    (nowAbsent : snapshot.members member = false) :
    rebuildMember initial member (snapshot :: older) =
      ⟨snapshot.revision, member, false⟩ :: rebuildMember initial member older := by
  simp [rebuildMember, wasPresent, nowAbsent]

theorem later_change_preserves_historical_membership (initial : PrimarySet) (member : Member)
    (history : List SetSnapshot) (next : SetSnapshot) (asOf : Revision)
    (newestFirst : (next :: history).Pairwise (fun newer older => older.revision ≤ newer.revision))
    (beforeChange : asOf < next.revision) :
    indexedAt initial (rebuildMember initial member (next :: history)) asOf member =
      indexedAt initial (rebuildMember initial member history) asOf member := by
  rw [rebuild_from_snapshots_matches_primary initial (next :: history) newestFirst]
  rw [rebuild_from_snapshots_matches_primary initial history (List.pairwise_cons.mp newestFirst).2]
  simp [snapshotAt, Nat.not_le_of_gt beforeChange]

def eraseQualified {Value Qualifier : Type} [DecidableEq Qualifier]
    (encode : Value → Qualifier) (target : Qualifier) (members : List Value) : List Value :=
  members.filter fun member => decide (encode member ≠ target)

def insertQualified {Value Qualifier : Type} [DecidableEq Qualifier]
    (encode : Value → Qualifier) (canonical : Value) (members : List Value) : List Value :=
  if (members.map encode).contains (encode canonical) then members else members ++ [canonical]

theorem qualifier_delete_agrees_with_primary {Value Qualifier : Type} [DecidableEq Qualifier]
    (encode : Value → Qualifier) (target : Qualifier) (members : List Value) :
    (eraseQualified encode target members).map encode = (members.map encode).filter (fun key => decide (key ≠ target)) := by
  induction members with
  | nil => rfl
  | cons member rest ih =>
    by_cases sameIdentity : encode member = target <;> simp_all [eraseQualified]

theorem qualifier_insert_is_idempotent {Value Qualifier : Type} [DecidableEq Qualifier]
    (encode : Value → Qualifier) (canonical : Value) (members : List Value) :
    insertQualified encode canonical (insertQualified encode canonical members) =
      insertQualified encode canonical members := by
  by_cases present : encode canonical ∈ members.map encode <;> simp [insertQualified, present]

theorem qualifier_delete_then_reinsert {Value Qualifier : Type} [DecidableEq Qualifier]
    (encode : Value → Qualifier) (reference canonical : Value) (members : List Value)
    (same : encode reference = encode canonical) :
    (insertQualified encode canonical (eraseQualified encode (encode reference) members)).map encode =
      (members.map encode).filter (fun key => decide (key ≠ encode reference)) ++ [encode reference] := by
  simp [insertQualified, qualifier_delete_agrees_with_primary, ← same]

example : eraseQualified id 12349 [12340, 0] = [12340, 0] := by decide
example : eraseQualified (· / 10) 1234 [12340, 0] = [0] := by decide

private def writes : List Mutation := [⟨30, 1, true⟩, ⟨20, 1, false⟩, ⟨10, 1, true⟩]
private def noMembers : PrimarySet := fun _ => false

example : indexedAt noMembers ((writes.filter Mutation.present).map indexEntry) 20 1 = true := by decide
example : indexedAt noMembers (writes.map indexEntry) 19 1 = true := by decide
example : indexedAt noMembers (writes.map indexEntry) 20 1 = false := by decide
example : indexedAt noMembers (writes.map indexEntry) 29 1 = false := by decide
example : indexedAt noMembers (writes.map indexEntry) 30 1 = true := by decide

end Maryk.SetIndexHistory
