import Std

namespace Maryk.TransactionIsolation

structure Snapshot (State : Type) where
  revision : Nat
  state : State

variable {State Result : Type}

def write (snapshot : Snapshot State) (state : State) : Snapshot State :=
  ⟨snapshot.revision + 1, state⟩

inductive CommittedSince : Snapshot State → Snapshot State → Prop where
  | same (snapshot) : CommittedSince snapshot snapshot
  | more {opened before} (committed : CommittedSince opened before) (state : State) :
      CommittedSince opened (write before state)

theorem revision_monotone {opened current : Snapshot State}
    (trace : CommittedSince opened current) : opened.revision ≤ current.revision := by
  induction trace with
  | same => exact Nat.le_refl _
  | more _ _ ih => exact Nat.le_trans ih (Nat.le_succ _)

theorem matching_revision_preserves_state {opened current : Snapshot State}
    (trace : CommittedSince opened current) (revision : current.revision = opened.revision) :
    current.state = opened.state := by
  cases trace with
  | same => rfl
  | more earlier _ =>
      have bound := revision_monotone earlier
      simp [write] at revision
      omega

/-- A preview reads private state. A commit checks the same opening fence before replay. -/
def preview (revision : Nat) (current : Snapshot State)
    (journal : State → Option (State × Result)) : Option (State × Result) :=
  if current.revision = revision then journal current.state else none

theorem preview_uses_opening_state {opened current : Snapshot State}
    (trace : CommittedSince opened current) (revision : current.revision = opened.revision)
    (journal : State → Option (State × Result)) :
    preview opened.revision current journal = journal opened.state := by
  simp [preview, revision, matching_revision_preserves_state trace revision]

theorem stale_preview_cannot_run (opened current : Snapshot State)
    (stale : opened.revision < current.revision) (journal : State → Option (State × Result)) :
    preview opened.revision current journal = none := by
  simp [preview, Nat.ne_of_gt stale]

def commit (revision : Nat) (current : Snapshot State)
    (journal : State → Option (State × Result)) : Option (Snapshot State × Result) := do
  let (next, result) ← preview revision current journal
  pure (write current next, result)

theorem accepted_commit_replays_the_preview
    (opened current : Snapshot State) (trace : CommittedSince opened current)
    (journal : State → Option (State × Result)) (published : Snapshot State) (result : Result)
    (accepted : commit opened.revision current journal = some (published, result)) :
    journal opened.state = some (published.state, result) := by
  by_cases matchesRevision : current.revision = opened.revision
  · unfold commit at accepted
    rw [preview_uses_opening_state trace matchesRevision] at accepted
    cases run : journal opened.state with
    | none => simp [run] at accepted
    | some replayed =>
        obtain ⟨state, output⟩ := replayed
        simp [run] at accepted
        obtain ⟨publishedEq, resultEq⟩ := accepted
        subst published
        subst result
        rfl
  · simp [commit, preview, matchesRevision] at accepted

private def initial : Snapshot (Bool × Bool) := ⟨10, (true, true)⟩
private def removeLeft : Bool × Bool → Option ((Bool × Bool) × Unit)
  | (_, right) => some ((false, right), ())
private def removeRight : Bool × Bool → Option ((Bool × Bool) × Unit)
  | (left, _) => some ((left, false), ())

-- Both provisional decisions are valid from the same view. Once either writer
-- has committed, the other request cannot act on its stale decision.
example : (preview initial.revision initial removeLeft).isSome &&
    (preview initial.revision initial removeRight).isSome := by decide

example : (commit initial.revision (write initial (false, true)) removeRight).isNone &&
    (commit initial.revision (write initial (true, false)) removeLeft).isNone := by decide

-- If the second writer substitutes the current revision for its absent opening
-- token, its stale decision can delete the remaining row.
example : ((commit 11 (write initial (false, true)) removeRight).map
    (fun result => result.1.state)) = some (false, false) := by decide

end Maryk.TransactionIsolation
