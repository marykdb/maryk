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

inductive AddAdmission where
  | existing
  | orphaned
  | absent
  deriving DecidableEq

def admitAdd (directory primary : Bool) : AddAdmission :=
  if directory then .existing else if primary then .orphaned else .absent

def probeWithPending (committed : Bool) (key : Nat) : List (Nat × Bool) → Bool
  | [] => committed
  | (updated, present) :: tail =>
    if updated = key then present else probeWithPending committed key tail

private theorem untouched_key_has_committed_presence (committed : Bool) (key : Nat)
    (pending : List (Nat × Bool)) (untouched : ∀ entry ∈ pending, entry.1 ≠ key) :
    probeWithPending committed key pending = committed := by
  induction pending with
  | nil => rfl
  | cons entry tail ih =>
    obtain ⟨updated, present⟩ := entry
    rw [probeWithPending, ite_eq_right (untouched (updated, present) (by simp))]
    exact ih (fun entry found => untouched entry (List.mem_cons_of_mem _ found))

/-- A fresh committed probe produces the same admission decision when the key
    has no staged modifications. Ordinary batch commits satisfy this at the
    start of each member. Atomic requests still inspect pending writes. -/
theorem committed_probe_matches_transaction_for_untouched_key (directory primary : Bool) (key : Nat)
    (pendingDirectory pendingPrimary : List (Nat × Bool))
    (directoryUntouched : ∀ entry ∈ pendingDirectory, entry.1 ≠ key)
    (primaryUntouched : ∀ entry ∈ pendingPrimary, entry.1 ≠ key) :
    admitAdd directory primary =
      admitAdd (probeWithPending directory key pendingDirectory) (probeWithPending primary key pendingPrimary) := by
  rw [untouched_key_has_committed_presence _ _ _ directoryUntouched,
    untouched_key_has_committed_presence _ _ _ primaryUntouched]

example : admitAdd false true = .orphaned ∧
    admitAdd (probeWithPending false 3 [(3, true)]) false = .existing := by decide

end Maryk.GuardedPrimaryWrite
