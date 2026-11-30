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

inductive Operation (State Result : Type) where
  | mutate (change : State → State)
  | readStaged (query : State → Result)
  | readCommitted (query : State → Result)

/-- The opening state supplies the retained view for committed queries. -/
def runOperations (opened staged : State) : List (Operation State Result) → State × List Result
  | [] => (staged, [])
  | .mutate change :: rest => runOperations opened (change staged) rest
  | .readStaged query :: rest =>
      let (next, values) := runOperations opened staged rest
      (next, query staged :: values)
  | .readCommitted query :: rest =>
      let (next, values) := runOperations opened staged rest
      (next, query opened :: values)

def mutationOrder : List (Operation State Result) → List (State → State)
  | [] => []
  | .mutate change :: rest => change :: mutationOrder rest
  | _ :: rest => mutationOrder rest

def omitCommittedReads : List (Operation State Result) → List (Operation State Result)
  | [] => []
  | .readCommitted _ :: rest => omitCommittedReads rest
  | operation :: rest => operation :: omitCommittedReads rest

theorem operation_state_follows_mutation_order (opened staged : State)
    (operations : List (Operation State Result)) :
    (runOperations opened staged operations).1 =
      (mutationOrder operations).foldl (fun state change => change state) staged := by
  induction operations generalizing staged with
  | nil => rfl
  | cons operation rest ih =>
      cases operation <;> simp [runOperations, mutationOrder, ih]

theorem committed_reads_preserve_mutation_order (operations : List (Operation State Result)) :
    mutationOrder (omitCommittedReads operations) = mutationOrder operations := by
  induction operations with
  | nil => rfl
  | cons operation rest ih =>
      cases operation <;> simp [omitCommittedReads, mutationOrder, ih]

theorem committed_reads_preserve_final_state (opened staged : State)
    (operations : List (Operation State Result)) :
    (runOperations opened staged (omitCommittedReads operations)).1 =
      (runOperations opened staged operations).1 := by
  simp [operation_state_follows_mutation_order, committed_reads_preserve_mutation_order]

private theorem run_operations_append (opened staged : State)
    (prior suffix : List (Operation State Result)) :
    runOperations opened staged (prior ++ suffix) =
      let (middle, earlier) := runOperations opened staged prior
      let (last, later) := runOperations opened middle suffix
      (last, earlier ++ later) := by
  induction prior generalizing staged with
  | nil => simp [runOperations]
  | cons operation rest ih =>
      cases operation <;> simp [runOperations, ih]

theorem interleaved_reads_use_their_selected_view (opened : State)
    (prior suffix : List (Operation State Result)) (query : State → Result) :
    let (middle, earlier) := runOperations opened opened prior
    let (_, later) := runOperations opened middle suffix
    (runOperations opened opened (prior ++ .readStaged query :: suffix)).2 =
      earlier ++ query ((mutationOrder prior).foldl (fun state change => change state) opened) :: later ∧
    (runOperations opened opened (prior ++ .readCommitted query :: suffix)).2 =
      earlier ++ query opened :: later := by
  simp [run_operations_append, runOperations, operation_state_follows_mutation_order]

def previewOperations (revision : Nat) (current : Snapshot State)
    (operations : List (Operation State Result)) : Option (State × List Result) :=
  preview revision current (fun opened => some (runOperations opened opened operations))

theorem matching_fence_runs_operations_from_opening_state {opened current : Snapshot State}
    (trace : CommittedSince opened current) (revision : current.revision = opened.revision)
    (operations : List (Operation State Result)) :
    previewOperations opened.revision current operations =
      some (runOperations opened.state opened.state operations) :=
  preview_uses_opening_state trace revision _

theorem stale_fence_prevents_operation_observations (opened current : Snapshot State)
    (stale : opened.revision < current.revision) (operations : List (Operation State Result)) :
    previewOperations opened.revision current operations = none :=
  stale_preview_cannot_run opened current stale _

-- A staged erase hides the row from Current but leaves it in the committed view.
theorem staged_erase_distinguishes_read_views :
    (runOperations true true [.mutate (fun _ => false), .readStaged id, .readCommitted id]).2 =
      [false, true] := by decide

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
