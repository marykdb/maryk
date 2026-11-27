import Std

namespace Maryk.SqlJoinCandidates

inductive Truth
  | yes | no | unknown
  deriving DecidableEq

inductive EvalError
  | incompatible | arithmetic
  deriving DecidableEq

def matchedRows (predicate : α → Except EvalError Truth) : List α → Except EvalError (List α)
  | [] => .ok []
  | row :: rows =>
    match predicate row with
    | .error error => .error error
    | .ok .yes => (matchedRows predicate rows).map (row :: ·)
    | .ok _ => matchedRows predicate rows

theorem pruning_preserves_matches_and_first_error (predicate : α → Except EvalError Truth)
    (candidate : α → Bool) (right : List α)
    (safe : ∀ row, candidate row = false → predicate row = .ok .no ∨ predicate row = .ok .unknown) :
    matchedRows predicate (right.filter candidate) = matchedRows predicate right := by
  induction right with
  | nil => rfl
  | cons row rows ih =>
    cases keep : candidate row with
    | false =>
      rcases safe row keep with result | result <;> simp [matchedRows, keep, ih, result]
    | true =>
      simp only [List.filter_cons, keep, ↓reduceIte, matchedRows, ih]

def leftJoinRow (predicate : α → Except EvalError Truth) (right : List α) : Except EvalError (List (Option α)) :=
  (matchedRows predicate right).map fun result => if result.isEmpty then [none] else result.map some

theorem pruning_preserves_left_join_with_occurrences (predicate : α → Except EvalError Truth)
    (candidate : α → Bool) (right : List α)
    (safe : ∀ row, candidate row = false → predicate row = .ok .no ∨ predicate row = .ok .unknown) :
    leftJoinRow predicate (right.filter candidate) = leftJoinRow predicate right := by
  simp [leftJoinRow, pruning_preserves_matches_and_first_error _ _ _ safe]

inductive Cell
  | exact (value : Nat)
  | text (value : String)
  | null
  deriving DecidableEq

def compareCells : Cell → Cell → Except EvalError Truth
  | .null, _ | _, .null => .ok .unknown
  | .exact a, .exact b => .ok (if a = b then .yes else .no)
  | .text a, .text b => .ok (if a = b then .yes else .no)
  | _, _ => .error .incompatible

-- Differently typed hash keys do not match, yet their comparison can fail.
example :
    let predicate := compareCells (.exact 1)
    let rows := [Cell.text "1"]
    matchedRows predicate rows = .error .incompatible ∧
      matchedRows predicate (rows.filter (· == .exact 1)) = .ok [] := by
  constructor <;> rfl

def andThen (first : Truth) (second : Except EvalError Truth) : Except EvalError Truth :=
  match first with
  | .no => .ok .no
  | .yes => second
  | .unknown => second.map fun result => if result = .no then .no else .unknown

example : andThen .no (.error .arithmetic) = .ok .no ∧
    andThen .unknown (.error .arithmetic) = .error .arithmetic := by
  constructor <;> rfl

end Maryk.SqlJoinCandidates
