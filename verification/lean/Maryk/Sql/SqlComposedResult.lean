import Maryk.Sql.SqlJoinCandidates

namespace Maryk.SqlComposedResult

open Maryk.SqlJoinCandidates

def insertBy (before : α → α → Bool) (value : α) : List α → List α
  | [] => [value]
  | head :: tail => if before value head then value :: head :: tail else head :: insertBy before value tail

theorem inserting_into_prefix_preserves_top_rows (before : α → α → Bool) (value : α)
    (entries : List α) (count : Nat) :
    (insertBy before value (entries.take count)).take count = (insertBy before value entries).take count := by
  induction count generalizing entries with
  | zero => simp
  | succ count ih =>
    cases entries with
    | nil => rfl
    | cons head tail =>
      cases ordered : before value head
      · simp only [List.take_succ_cons, insertBy, ordered, Bool.false_eq_true, ↓reduceIte, List.cons.injEq, true_and]
        exact ih tail
      · simp [List.take_succ_cons, insertBy, ordered]
        cases count <;> simp [List.take_take, Nat.min_eq_left (Nat.le_succ _)]

def allOrdered (before : α → α → Bool) (input : List α) (ordered : List α) : List α :=
  input.foldl (fun rows row => insertBy before row rows) ordered

def prefixOrdered (before : α → α → Bool) (count : Nat) (input : List α) (initial : List α) : List α :=
  input.foldl (fun rows row => (insertBy before row rows).take count) initial

theorem each_top_prefix_matches_the_full_order (before : α → α → Bool) (count : Nat)
    (input ordered : List α) :
    prefixOrdered before count input (ordered.take count) = (allOrdered before input ordered).take count := by
  induction input generalizing ordered with
  | nil => rfl
  | cons row rest ih =>
    simp only [prefixOrdered, allOrdered, List.foldl_cons]
    rw [inserting_into_prefix_preserves_top_rows]
    exact ih _

theorem filtered_offset_limit_matches_full_order (before : α → α → Bool) (whereClause : α → Bool)
    (input : List α) (offset limit : Nat) :
    (prefixOrdered before (offset + limit) (input.filter whereClause) []).drop offset =
      ((allOrdered before (input.filter whereClause) []).drop offset).take limit := by
  have equivalent := each_top_prefix_matches_the_full_order before (offset + limit) (input.filter whereClause) []
  simp only [List.take_nil] at equivalent
  rw [equivalent]
  simp [List.drop_take]

/-- Each LEFT JOIN may independently prune definite nonmatches. Filtering,
    sorting and paging the resulting occurrences preserves that equality. -/
theorem composed_left_join_page_equivalent (left : List α) (right : List β)
    (predicate : α → β → Except EvalError Truth) (candidate : α → β → Bool)
    (finish : List (Except EvalError (List (Option β))) → γ)
    (safe : ∀ l r, candidate l r = false → predicate l r = .ok .no ∨ predicate l r = .ok .unknown) :
    finish (left.map fun l => leftJoinRow (predicate l) (right.filter (candidate l))) =
      finish (left.map fun l => leftJoinRow (predicate l) right) := by
  congr 1
  exact List.map_congr_left fun l _ => pruning_preserves_left_join_with_occurrences _ _ _ (safe l)

end Maryk.SqlComposedResult
