import Std

namespace Maryk.JournalCutoverRecovery

/-- Cursors describe positions durably acknowledged by one consumer. The
    coordinated cutover closes the old region before activation is allowed. -/
inductive Cursor
  | draining (acknowledged : Nat)
  | commitOrdered (acknowledged : Nat)
  deriving DecidableEq

def remaining (old current : List α) : Cursor → List α
  | .draining acknowledged => old.drop acknowledged ++ current
  | .commitOrdered acknowledged => current.drop acknowledged

def activate (old : List α) : Cursor → Option Cursor
  | .draining acknowledged => if old.length ≤ acknowledged then some (.commitOrdered 0) else none
  | .commitOrdered _ => none

theorem activation_requires_drained_backlog (old : List α) (acknowledged : Nat)
    (transition : activate old (.draining acknowledged) = some (.commitOrdered 0)) :
    old.drop acknowledged = [] := by
  by_cases drained : old.length ≤ acknowledged
  · exact List.drop_eq_nil_of_le drained
  · simp [activate, drained] at transition

theorem crash_on_either_side_of_durable_activation_preserves_remaining_events
    (old current : List α) (acknowledged : Nat)
    (transition : activate old (.draining acknowledged) = some (.commitOrdered 0)) :
    remaining old current (.draining acknowledged) = remaining old current (.commitOrdered 0) := by
  simp [remaining, activation_requires_drained_backlog old acknowledged transition]

theorem legacy_page_then_resume_preserves_every_occurrence
    (old current : List α) (acknowledged count : Nat) :
    ((old.drop acknowledged).take count) ++ remaining old current (.draining (acknowledged + count)) =
      remaining old current (.draining acknowledged) := by
  rw [remaining, ← List.append_assoc, ← List.drop_drop, List.take_append_drop]
  rfl

theorem commit_ordered_page_then_resume_preserves_every_occurrence
    (old current : List α) (acknowledged count : Nat) :
    ((current.drop acknowledged).take count) ++ remaining old current (.commitOrdered (acknowledged + count)) =
      remaining old current (.commitOrdered acknowledged) := by
  rw [remaining, ← List.drop_drop, List.take_append_drop]
  rfl

-- There is no valid activation from a cursor with a remaining legacy item.
example : activate [1, 2, 3] (.draining 2) = none := by decide

end Maryk.JournalCutoverRecovery
