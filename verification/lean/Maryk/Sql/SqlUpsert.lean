import Std

namespace Maryk.SqlUpsert

structure Row where
  key : Nat
  token : Nat
  value : Nat
  deleted : Bool
deriving DecidableEq

inductive ConflictTarget where
  | primaryKey
  | unique
deriving DecidableEq

/-- Primary keys occupy storage until hard deletion. Unique claims belong to live rows. -/
def claims (target : ConflictTarget) (incoming stored : Row) : Bool :=
  match target with
  | .primaryKey => stored.key == incoming.key
  | .unique => !stored.deleted && stored.token == incoming.token

def hasConflict (target : ConflictTarget) (incoming : Row) (primary : List Row) : Bool :=
  primary.any (claims target incoming)

theorem existing_primary_key_blocks_insert (incoming owner : Row) (primary : List Row)
    (stored : owner ∈ primary) (sameKey : owner.key = incoming.key) :
    hasConflict .primaryKey incoming primary = true := by
  exact List.any_eq_true.mpr ⟨owner, stored, by simp [claims, sameKey]⟩

theorem soft_deleted_row_releases_unique_value (incoming owner : Row) (deleted : owner.deleted = true) :
    claims .unique incoming owner = false := by
  simp [claims, deleted]

inductive Action where
  | insert
  | ignore
  | update
deriving DecidableEq

def plan (target : ConflictTarget) (incoming : Row) (primary : List Row) (doUpdate : Bool) : Action :=
  if hasConflict target incoming primary then
    if doUpdate then .update else .ignore
  else .insert

theorem occupied_primary_key_chooses_the_conflict_action
    (incoming owner : Row) (primary : List Row)
    (stored : owner ∈ primary) (sameKey : owner.key = incoming.key) :
    plan .primaryKey incoming primary false = .ignore ∧
      plan .primaryKey incoming primary true = .update := by
  simp [plan, existing_primary_key_blocks_insert incoming owner primary stored sameKey]

def updateConflict (owner incoming : Row) : Row :=
  { owner with value := incoming.value }

theorem upsert_update_keeps_deleted_state (owner incoming : Row) :
    (updateConflict owner incoming).deleted = owner.deleted ∧
    (updateConflict owner incoming).key = owner.key := ⟨rfl, rfl⟩

private def hidden : Row := ⟨1, 10, 20, true⟩
private def incoming : Row := ⟨1, 10, 30, false⟩

-- Applying the query's live filter before probing primary ownership misses the owner.
example : hasConflict .primaryKey incoming ([hidden].filter (fun row => !row.deleted)) = false ∧
    hasConflict .primaryKey incoming [hidden] = true ∧
    hasConflict .unique incoming [hidden] = false := by decide

end Maryk.SqlUpsert
