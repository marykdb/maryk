import Std

namespace Maryk.SubscriptionQueryOwnership

inductive Filter (operand : Type)
  | members (allowed : operand)
  | and (left right : Filter operand)
  | or (left right : Filter operand)
  | not (inner : Filter operand)

def Filter.resolve (read : α → β) : Filter α → Filter β
  | .members allowed => .members (read allowed)
  | .and left right => .and (left.resolve read) (right.resolve read)
  | .or left right => .or (left.resolve read) (right.resolve read)
  | .not inner => .not (inner.resolve read)

def Filter.accepts (read : α → List Nat) (value : Nat) : Filter α → Bool
  | .members allowed => (read allowed).contains value
  | .and left right => left.accepts read value && right.accepts read value
  | .or left right => left.accepts read value || right.accepts read value
  | .not inner => !(inner.accepts read value)

structure Row where
  key : Nat
  value : Nat
  deriving DecidableEq

def primaryView (query : Filter α) (read : α → List Nat) (rows : List Row) : List Row :=
  rows.filter fun row => query.accepts read row.value

theorem resolved_filter_has_submitted_meaning (query : Filter α) (submitted : α → List Nat)
    (value : Nat) : (query.resolve submitted).accepts id value = query.accepts submitted value := by
  induction query <;> simp_all [Filter.resolve, Filter.accepts]

/-- The primary rows may change between materializations. The operands used to
    decide membership at each position come from submission in every case. -/
theorem frozen_query_agrees_at_every_primary_snapshot (query : Filter α)
    (submitted : α → List Nat) (snapshots : List (List Row)) :
    snapshots.map (primaryView (query.resolve submitted) id) =
      snapshots.map (primaryView query submitted) := by
  simp [primaryView, resolved_filter_has_submitted_meaning]

inductive Delta
  | unchanged | addition | removal | change
  deriving DecidableEq

def membershipDelta (wasPresent isPresent : Bool) : Delta :=
  match wasPresent, isPresent with
  | false, false => .unchanged
  | false, true => .addition
  | true, false => .removal
  | true, true => .change

theorem frozen_query_preserves_live_transition (query : Filter α) (submitted : α → List Nat)
    (before after : Nat) :
    membershipDelta ((query.resolve submitted).accepts id before) ((query.resolve submitted).accepts id after) =
      membershipDelta (query.accepts submitted before) (query.accepts submitted after) := by
  simp [resolved_filter_has_submitted_meaning]

private def opening : List Row := [⟨10, 1⟩, ⟨20, 2⟩]
private def submitted : Unit → List Nat := fun _ => [1, 3]
private def callerChanged : Unit → List Nat := fun _ => [2]
private def query : Filter Unit := .and (.members ()) (.not (.not (.members ())))

example : primaryView query callerChanged opening = [⟨20, 2⟩] ∧
    primaryView (query.resolve submitted) id opening = [⟨10, 1⟩] := by decide

example : membershipDelta (query.accepts submitted 1) (query.accepts (fun _ => [1]) 3) = .removal ∧
    membershipDelta ((query.resolve submitted).accepts id 1) ((query.resolve submitted).accepts id 3) = .change := by
  decide

end Maryk.SubscriptionQueryOwnership
