import Maryk.Replay.ReferencedView

namespace Maryk.RemoteAnchoredOpening

open ReferencedView

set_option autoImplicit false

inductive StartKind
  | primary
  | keyDerivedIndex
  | recordDerivedIndex
  | unknown

/-- An outer none signals a gap. An inner none is an opening with no effective cut. -/
def reconnectCut (start : StartKind) (openingCap retryCap : Bool) (resolvedAgain : Option Nat) :
    Option (Option Nat) :=
  match start with
  | .primary => some resolvedAgain
  | .keyDerivedIndex => if openingCap && retryCap then some resolvedAgain else none
  | .recordDerivedIndex | .unknown => none

def selectedRows (current : List Nat) (descending inclusive : Bool) (cut : Option Nat) (limit : Nat) :
    List Nat :=
  (current.filter (insideOpeningIndexCut descending inclusive cut)).take limit

/-- Both admitted plans derive the cut solely from the original request and key.
    Start classification uses the serving peer's plan, which may differ from the local model. -/
theorem rebuild_preserves_original_cut_or_reports_gap (advertisedStart : StartKind) (openingCap retryCap : Bool)
    (original resolvedAgain : Option Nat) (current : List Nat) (descending inclusive : Bool) (limit : Nat)
    (primaryStable : advertisedStart = .primary → resolvedAgain = original)
    (equalityStable : advertisedStart = .keyDerivedIndex → openingCap = true → retryCap = true →
      resolvedAgain = original) :
    let result := (reconnectCut advertisedStart openingCap retryCap resolvedAgain).map
      (fun cut => selectedRows current descending inclusive cut limit)
    result = none ∨ result = some (selectedRows current descending inclusive original limit) := by
  cases advertisedStart with
  | primary => exact Or.inr (by simp [reconnectCut, primaryStable rfl])
  | keyDerivedIndex =>
    cases openingCap <;> cases retryCap <;> simp [reconnectCut, equalityStable]
  | recordDerivedIndex => exact Or.inl rfl
  | unknown => exact Or.inl rfl

-- A local model can plan a primary seek while the serving model selects a mutable index.
example : selectedRows [10, 30, 40] false false (some 5) 2 ≠
    selectedRows [10, 30, 40] false false (some 20) 2 ∧
    reconnectCut .primary true true (some 5) = some (some 5) ∧
    reconnectCut .recordDerivedIndex true true (some 5) = none := by decide

end Maryk.RemoteAnchoredOpening
