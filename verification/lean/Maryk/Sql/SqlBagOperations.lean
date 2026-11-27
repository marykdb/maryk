import Std

namespace Maryk.SqlBagOperations

variable {α : Type} [DecidableEq α]

def countRows (value : α) : List α → Nat
  | [] => 0
  | row :: rest => (if row = value then 1 else 0) + countRows value rest

def consume (remaining : α → Nat) (row : α) (value : α) : Nat :=
  if row = value then remaining value - 1 else remaining value

/-- Each left occurrence uses one right occurrence if it is still available.
    INTERSECT ALL emits the matches. EXCEPT ALL emits the unmatched rows. -/
def selectRows (keepMatches : Bool) (remaining : α → Nat) : List α → List α
  | [] => []
  | row :: rest =>
    let tail := selectRows keepMatches (consume remaining row) rest
    if decide (0 < remaining row) == keepMatches then row :: tail else tail

theorem occurrence_count (keepMatches : Bool) (remaining : α → Nat) (left : List α) (key : α) :
    countRows key (selectRows keepMatches remaining left) =
      if keepMatches then min (countRows key left) (remaining key) else countRows key left - remaining key := by
  induction left generalizing remaining with
  | nil => simp [selectRows, countRows]
  | cons row rest ih =>
    by_cases same : row = key
    · subst row
      cases keepMatches <;> by_cases present : 0 < remaining key <;>
        simp [selectRows, countRows, consume, ih, present]
      all_goals omega
    · cases keepMatches <;> by_cases present : 0 < remaining row <;>
        simp [selectRows, countRows, consume, ih, same, present]

theorem intersect_all_count (left right : List α) (key : α) :
    countRows key (selectRows true (fun row => countRows row right) left) =
      min (countRows key left) (countRows key right) := by
  simp [occurrence_count]

theorem except_all_count (left right : List α) (key : α) :
    countRows key (selectRows false (fun row => countRows row right) left) =
      countRows key left - countRows key right := by
  simp [occurrence_count]

/-- Duplicate elimination within one result and across inputs uses a
    canonical row key supplied by SQL value semantics. -/
theorem union_all_count (left right : List α) (key : α) :
    countRows key (left ++ right) = countRows key left + countRows key right := by
  induction left with
  | nil => simp [countRows]
  | cons row rest ih => simp [countRows, ih, Nat.add_assoc]

-- NULL is a grouped value in set operands. Two occurrences on the left
-- minus one on the right leave one NULL, alongside the ordinary value.
example :
    selectRows false (fun row => countRows row [none]) ([none, some 7, none] : List (Option Nat)) =
      [some 7, none] := by decide

end Maryk.SqlBagOperations
