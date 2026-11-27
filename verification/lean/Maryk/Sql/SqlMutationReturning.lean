import Std

namespace Maryk.SqlMutationReturning

abbrev Image (Value : Type) := Nat → Option Value

inductive Mutation (Value : Type) where
  | insert (new : Image Value)
  | update (writes : Nat → Option (Option Value))
  | delete

structure Member (Value : Type) where
  target : Nat
  statement : Nat
  old : Image Value
  mutation : Mutation Value

-- Independent interpretation of the committed primary write. The DELETE result
-- uses the preimage; the receipt supplies its own revision separately.
def durableImage (member : Member V) : Option (Image V) :=
  match member.mutation with
  | .insert new => some new
  | .update writes => some fun column => (writes column).getD (member.old column)
  | .delete => none

-- Planner computes a projection before dispatch. An explicit NULL is some none.
def plannedValue (member : Member V) (column : Nat) : Option V :=
  match member.mutation with
  | .insert new => new column
  | .update writes =>
    match writes column with
    | some value => value
    | none => member.old column
  | .delete => member.old column

theorem planned_projection_matches_durable_image (member : Member V) (columns : List Nat) :
    columns.map (plannedValue member) =
      columns.map ((durableImage member).getD member.old) := by
  rcases member with ⟨target, statement, old, mutation⟩
  cases mutation with
  | insert | delete => rfl
  | update writes =>
    apply List.map_congr_left
    intro col _
    cases found : writes col <;> simp [plannedValue, durableImage, found]

structure Returned (Value : Type) where
  statement : Nat
  values : List (Option Value)
  revision : Nat

def result (committed : Bool) (columns : Nat → List Nat)
    (members : List (Member V)) (receipt : List Nat) : Nat × List (Returned V) :=
  if committed then
    (members.length, List.zipWith
      (fun member revision => ⟨member.statement, (columns member.statement).map (plannedValue member), revision⟩)
      members receipt)
  else (0, [])

theorem rejected_batch_returns_no_success (columns : Nat → List Nat)
    (members : List (Member V)) (receipt : List Nat) :
    result false columns members receipt = (0, []) := rfl

theorem committed_rows_follow_member_receipts (columns : Nat → List Nat)
    (members : List (Member V)) (receipt : List Nat)
    (aligned : receipt.length = members.length) :
    (result true columns members receipt).1 = members.length ∧
      (result true columns members receipt).2.length = members.length ∧
      (result true columns members receipt).2 = List.zipWith
        (fun member revision =>
          ⟨member.statement, (columns member.statement).map ((durableImage member).getD member.old), revision⟩)
        members receipt := by
  have projections :
      (fun (member : Member V) revision =>
        (⟨member.statement, (columns member.statement).map (plannedValue member), revision⟩ : Returned V)) =
      (fun member revision =>
        ⟨member.statement, (columns member.statement).map ((durableImage member).getD member.old), revision⟩) := by
    funext member revision
    rw [planned_projection_matches_durable_image]
  simp [result, projections, List.length_zipWith, aligned]

-- The planner admits each target at most once in a joined statement.
def admit [DecidableEq Key] (targets : List Key) : Option (List Key) :=
  if targets.Nodup then some targets else none

theorem duplicate_join_rejects_before_dispatch [DecidableEq Key] (targets : List Key)
    (duplicate : ¬ targets.Nodup) : admit targets = none := by simp [admit, duplicate]

end Maryk.SqlMutationReturning
