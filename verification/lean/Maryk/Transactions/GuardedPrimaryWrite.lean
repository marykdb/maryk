import Std

namespace Maryk.GuardedPrimaryWrite

structure State where
  revision : Nat
  row : Option Nat
  history : List (Nat × Option Nat)
  deriving DecidableEq

-- An edit or deletion uses an expected record revision. Native transactions
-- check that revision and publish the row and history in the same commit.
def write (state : State) (expected version : Nat) (row : Option Nat) : State :=
  if state.revision = expected ∧ state.revision < version then
    ⟨version, row, state.history ++ [(version, row)]⟩
  else state

theorem stale_guard_preserves_row_and_history (state : State) (expected version : Nat)
    (row : Option Nat) (stale : state.revision ≠ expected) :
    write state expected version row = state := by simp [write, stale]

theorem competing_mutations_publish_only_the_winner (state : State) (first second : Nat)
    (newRow contender : Option Nat) (newer : state.revision < first) :
    write (write state state.revision first newRow) state.revision second contender =
      ⟨first, newRow, state.history ++ [(first, newRow)]⟩ := by
  simp [write, newer, (Nat.ne_of_lt newer).symm]

theorem successful_write_publishes_row_and_history_together (state : State) (version : Nat)
    (row : Option Nat) (newer : state.revision < version) :
    let next := write state state.revision version row
    next.row = row ∧ next.history = state.history ++ [(next.revision, row)] := by
  simp [write, newer]

end Maryk.GuardedPrimaryWrite
