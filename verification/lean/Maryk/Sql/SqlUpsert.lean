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

/-- Binding is independent of row existence. An assignment is evaluated only
    after admission and only in the update branch. -/
def runBoundUpsert (bound : Bool) (action : Action) (inserted : Nat)
    (evaluate : Unit → Option Nat) : Option Nat :=
  if !bound then none else
    match action with
    | .insert => some inserted
    | .ignore => none
    | .update => evaluate ()

theorem invalid_assignment_blocks_every_upsert_path (action : Action) (inserted : Nat)
    (evaluate : Unit → Option Nat) : runBoundUpsert false action inserted evaluate = none := rfl

theorem insertion_is_independent_of_conflict_evaluation (inserted : Nat)
    (evaluate : Unit → Option Nat) : runBoundUpsert true .insert inserted evaluate = some inserted := rfl

def updateConflict (owner incoming : Row) : Row :=
  { owner with value := incoming.value }

theorem upsert_update_keeps_deleted_state (owner incoming : Row) :
    (updateConflict owner incoming).deleted = owner.deleted ∧
    (updateConflict owner incoming).key = owner.key := ⟨rfl, rfl⟩

inductive FieldReference where
  | bare (path : List Nat)
  | target (path : List Nat)
  | excluded (path : List Nat)

def readField (target excluded : List Nat → Option Value) : FieldReference → Option Value
  | .bare path | .target path => target path
  | .excluded path => excluded path

/-- The two row images have the same field definitions. Preparation can use the target
    schema for type binding without changing which image execution reads. -/
def typeReference : FieldReference → FieldReference
  | .excluded path => .target path
  | reference => reference

theorem prepared_conflict_binding_matches_declared_field_type
    (target excluded : List Nat → Option Definition) (sameSchema : excluded = target)
    (reference : FieldReference) :
    readField target (fun _ => none) (typeReference reference) =
      readField target excluded reference := by
  cases reference <;> simp [readField, typeReference, sameSchema]

-- The target and excluded often have different values even though both fields type-check.
example : readField (fun _ => some 3) (fun _ => some 7) (.bare [1]) = some 3 ∧
    readField (fun _ => some 3) (fun _ => some 7) (.excluded [1]) = some 7 := by decide

private def hidden : Row := ⟨1, 10, 20, true⟩
private def incoming : Row := ⟨1, 10, 30, false⟩

-- Applying the query's live filter before probing primary ownership misses the owner.
example : hasConflict .primaryKey incoming ([hidden].filter (fun row => !row.deleted)) = false ∧
    hasConflict .primaryKey incoming [hidden] = true ∧
    hasConflict .unique incoming [hidden] = false := by decide

end Maryk.SqlUpsert
