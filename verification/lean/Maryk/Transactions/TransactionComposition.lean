import Maryk.Transactions.Savepoints
import Maryk.Transactions.TransactionReceipts

namespace Maryk.TransactionComposition

open TransactionReceipts (Outcome Receipt Stored)

structure Row where
  maximum : Nat
  entries : List (Nat × Nat)
  items : List Nat
  revision : Nat
  deriving DecidableEq

inductive Write where
  | allocate (value : Nat)
  | appendIf (expected value : Nat)
  deriving DecidableEq

structure Result where
  allocated : Option Nat
  revision : Nat
  deriving DecidableEq

def rebound (lastWrite : Option (Nat × Nat)) (expected : Nat) : Nat :=
  match lastWrite with
  | some (staged, durable) => if expected = staged then durable else expected
  | none => expected

def step (row : Row) (revision : Nat) (lastWrite : Option (Nat × Nat)) (write : Write) :
    Option (Row × Result) :=
  match write with
  | .allocate value =>
    let key := row.maximum + 1
    some (⟨key, row.entries ++ [(key, value)], row.items, revision⟩, ⟨some key, revision⟩)
  | .appendIf expected value =>
    if rebound lastWrite expected = row.revision then
      some ({ row with items := row.items ++ [value], revision := revision }, ⟨none, revision⟩)
    else none

def replay (row : Row) (stagingClock durableClock : Nat) (lastWrite : Option (Nat × Nat)) :
    List Write → Option (Row × List Result)
  | [] => some (row, [])
  | write :: rest => do
    let staged := stagingClock + 1
    let durable := durableClock + 1
    let (next, result) ← step row durable lastWrite write
    let (final, results) ← replay next staged durable (some (staged, durable)) rest
    pure (final, result :: results)

structure Journal where
  stagingClock : Nat
  writes : List Write
  deriving DecidableEq

abbrev TransactionState := Stored Row Journal (List Result)

def submit (revisionMatches : Bool) (durableClock : Nat) (journal : Journal) (state : TransactionState) :
    TransactionState × Outcome (List Result) :=
  match state.receipt with
  | some _ =>
    TransactionReceipts.attempt (fun row _ => (row, [])) revisionMatches journal state
  | none =>
    if revisionMatches then
      match replay state.data journal.stagingClock durableClock none journal.writes with
      | some (next, results) => (⟨next, some ⟨journal, results⟩⟩, .committed results)
      | none => (state, .conflict)
    else (state, .conflict)

theorem submit_after_rollback (row : Row) (stagingClock durableClock : Nat)
    (kept discarded continued : List Write)
    (markers : List Savepoints.Marker) (marker : Savepoints.Marker)
    (position : marker.position = kept.length) :
    let remaining := (Savepoints.trim ⟨kept ++ discarded, markers⟩ marker false).journal
    submit true durableClock ⟨stagingClock, remaining ++ continued⟩ ⟨row, none⟩ =
      submit true durableClock ⟨stagingClock, kept ++ continued⟩ ⟨row, none⟩ := by
  dsimp only
  rw [Savepoints.rollback_restores_journal_prefix kept discarded markers marker position]

theorem stale_first_submission_changes_nothing (row : Row) (durableClock : Nat) (journal : Journal) :
    submit false durableClock journal ⟨row, none⟩ = (⟨row, none⟩, .conflict) := rfl

theorem failing_write_changes_nothing (row : Row) (durableClock : Nat) (journal : Journal)
    (failed : replay row journal.stagingClock durableClock none journal.writes = none) :
    submit true durableClock journal ⟨row, none⟩ = (⟨row, none⟩, .conflict) := by
  simp [submit, failed]

theorem guarded_append_rejects_allocation_on_failure (row : Row)
    (stagingClock durableClock kept expected item : Nat)
    (staleStaging : expected ≠ stagingClock + 1)
    (staleDurable : expected ≠ durableClock + 1) :
    submit true durableClock ⟨stagingClock, [.allocate kept, .appendIf expected item]⟩ ⟨row, none⟩ =
      (⟨row, none⟩, .conflict) := by
  apply failing_write_changes_nothing
  simp [replay, step, rebound, staleStaging, staleDurable]

theorem matching_retry_returns_original_results (dataNow : Row)
    (receipt : Receipt Journal (List Result)) (revisionMatches : Bool) (durableClock : Nat)
    (journal : Journal) (same : receipt.journal = journal) :
    submit revisionMatches durableClock journal ⟨dataNow, some receipt⟩ =
      (⟨dataNow, some receipt⟩, .committed receipt.response) :=
  TransactionReceipts.matching_retry_has_no_second_effect (fun row _ => (row, []))
    revisionMatches journal receipt dataNow same

theorem every_retry_prefix_preserves_data_and_receipt (dataNow : Row)
    (receipt : Receipt Journal (List Result)) (requests : List (Bool × Nat × Journal)) :
    requests.foldl (fun state (revisionMatches, durableClock, journal) =>
      (submit revisionMatches durableClock journal state).1)
      ⟨dataNow, some receipt⟩ = ⟨dataNow, some receipt⟩ := by
  induction requests with
  | nil => rfl
  | cons request rest ih =>
    obtain ⟨revisionMatches, durableClock, journal⟩ := request
    by_cases same : receipt.journal = journal
    · simpa [submit, TransactionReceipts.attempt, same] using ih
    · simpa [submit, TransactionReceipts.attempt, same] using ih

theorem rollback_commit_and_recovery (row dataNow : Row)
    (stagingClock durableClock retryClock kept item : Nat) (discarded : List Write) :
    let point : Savepoints.Marker := ⟨0, 0⟩
    let staged := Savepoints.trim ⟨discarded, [point]⟩ point false
    let journal : Journal := ⟨stagingClock, staged.journal ++ [.allocate kept, .appendIf (stagingClock + 1) item]⟩
    let key := row.maximum + 1
    let final : Row := ⟨key, row.entries ++ [(key, kept)], row.items ++ [item], durableClock + 2⟩
    let results : List Result := [⟨some key, durableClock + 1⟩, ⟨none, durableClock + 2⟩]
    let receipt : Receipt Journal (List Result) := ⟨journal, results⟩
    submit true durableClock journal ⟨row, none⟩ = (⟨final, some receipt⟩, .committed results) ∧
      submit false retryClock journal ⟨dataNow, some receipt⟩ =
        (⟨dataNow, some receipt⟩, .committed results) := by
  dsimp only
  constructor
  · simp [Savepoints.trim, submit, replay, step, rebound]
  · exact matching_retry_returns_original_results _ _ _ _ _ rfl

-- Submitting the discarded suffix changes which staged revision is current.
example :
    let row : Row := ⟨1, [(1, 10)], [20], 8⟩
    let discarded : List Write := [.allocate 11, .appendIf 101 21]
    let retained : List Write := [.allocate 12, .appendIf 101 22]
    (submit true 20 ⟨100, discarded ++ retained⟩ ⟨row, none⟩).1.data = row ∧
    (submit true 20 ⟨100, retained⟩ ⟨row, none⟩).1.data = ⟨2, [(1, 10), (2, 12)], [20, 22], 22⟩ := by
  decide

structure AmbientScope where
  owner : Nat
  transaction : Nat
  readOnly : Bool
  deriving DecidableEq

inductive WriteDestination where
  | durable
  | denied
  | staged (transaction : Nat)
  deriving DecidableEq

def ambientWrite (owner : Nat) (scopes : List AmbientScope) : WriteDestination :=
  match scopes.find? (fun scope => decide (scope.owner = owner)) with
  | none => .durable
  | some scope => if scope.readOnly then .denied else .staged scope.transaction

/-- Other stores' inner scopes cannot shadow the owner's nearest transaction. -/
theorem other_store_scopes_preserve_write_destination
    (outer : AmbientScope) (outerAncestors inner : List AmbientScope)
    (distinct : ∀ scope ∈ inner, scope.owner ≠ outer.owner) :
    ambientWrite outer.owner (inner ++ outer :: outerAncestors) =
      (if outer.readOnly then .denied else .staged outer.transaction) := by
  induction inner with
  | nil => simp [ambientWrite]
  | cons scope rest ih =>
    have head := distinct scope (by simp)
    have tail : ∀ enclosed ∈ rest, enclosed.owner ≠ outer.owner :=
      fun enclosed member => distinct enclosed (List.mem_cons_of_mem _ member)
    simpa [ambientWrite, head] using ih tail

-- Retaining only the innermost scope routes the outer store's write durably.
example :
    ambientWrite 1 [⟨2, 20, false⟩] = .durable ∧
      ambientWrite 1 [⟨2, 20, false⟩, ⟨1, 10, true⟩] = .denied := by decide

end Maryk.TransactionComposition
