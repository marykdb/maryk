import Maryk.Replay.SnapshotHandoff
import Maryk.Transactions.TransactionReceipts

namespace Maryk.ReceiptRecoverySchedule

open SnapshotHandoff TransactionReceipts

structure RecoveryState (Item Response : Type) where
  durable : Stored (List Item) (List Item) Response
  floor : JournalPosition
  consumer : JournalConsumer Item
  sawGap : Bool
  reply : Option (Outcome Response)

inductive Action (Item : Type)
  | retry (revisionMatches : Bool)
  | prune (through : JournalPosition)
  | poll
  | reopen (snapshotCursor : JournalPosition)
  | deliver (entry : JournalEntry Item)

def recoveryStep {Item Response : Type} [DecidableEq Item] (journal : List Item)
    (makeResponse : Response) (state : RecoveryState Item Response) : Action Item → RecoveryState Item Response
  | .retry revisionMatches =>
    let (durable, outcome) := attempt (fun data additions => (data ++ additions, makeResponse))
      revisionMatches journal state.durable
    { state with durable, reply := some outcome }
  | .prune through => { state with floor := ⟨max state.floor.position through.position⟩ }
  | .poll =>
    match state.consumer with
    | .requiresSnapshot _ => state
    | .open cursor _ =>
      if cursor.position < state.floor.position then
        { state with consumer := .requiresSnapshot cursor, sawGap := true }
      else state
  | .reopen cursor => { state with consumer := .open cursor state.durable.data }
  | .deliver entry => { state with consumer := consumeJournalAppend state.consumer entry true }

/-- Once the atomic write is durable, every prefix of recovery work preserves
    primary data and the stored receipt. A lost reply only affects the peer. -/
theorem recovery_prefix_preserves_durable_write {Item Response : Type} [DecidableEq Item]
    (journal : List Item) (makeResponse : Response) (state : RecoveryState Item Response)
    (receipt : Receipt (List Item) Response) (stored : state.durable.receipt = some receipt)
    (actions : List (Action Item)) :
    (actions.foldl (recoveryStep journal makeResponse) state).durable = state.durable := by
  induction actions generalizing state with
  | nil => rfl
  | cons action rest ih =>
    have unchanged : (recoveryStep journal makeResponse state action).durable = state.durable := by
      cases action with
      | retry => simp [recoveryStep, attempt, stored]
      | prune => rfl
      | poll =>
        cases opened : state.consumer <;> simp [recoveryStep, opened]
        split <;> rfl
      | reopen => rfl
      | deliver => rfl
    have stillStored : (recoveryStep journal makeResponse state action).durable.receipt = some receipt := by
      rw [unchanged, stored]
    simpa only [List.foldl_cons, unchanged] using ih _ stillStored

inductive RetryAt
  | beforePrune
  | afterPrune
  | afterOpening

def schedule {Item : Type} (retryAt : RetryAt) (floor opening : JournalPosition)
    (covered : JournalEntry Item) : List (Action Item) :=
  match retryAt with
  | .beforePrune => [.retry false, .prune floor, .poll, .reopen opening, .deliver covered]
  | .afterPrune => [.prune floor, .retry false, .poll, .reopen opening, .deliver covered]
  | .afterOpening => [.prune floor, .poll, .reopen opening, .retry false, .deliver covered]

/-- Recovery starts with the committed primary image and a reply the client did
    not receive. Retention changes the journal's floor independently of it. -/
theorem retry_around_pruning_and_opening_recovers_exact_view {Item Response : Type} [DecidableEq Item]
    (retryAt : RetryAt) (journal before changesWhileOffline : List Item) (receipt : Response)
    (cursor floor opening : JournalPosition) (covered next : JournalEntry Item)
    (pruned : cursor.position < floor.position) (alreadyCovered : covered.key.position ≤ opening.position)
    (subsequent : opening.position < next.key.position) :
    let primary := before ++ journal ++ changesWhileOffline
    let durable : Stored (List Item) (List Item) Response := ⟨primary, some ⟨journal, receipt⟩⟩
    let start : RecoveryState Item Response := ⟨durable, cursor, .open cursor before, false, none⟩
    let recovered := (schedule retryAt floor opening covered).foldl (recoveryStep journal receipt) start
    recovered = ⟨durable, floor, .open opening primary, true, some (.committed receipt)⟩ ∧
      consumeJournalAppend recovered.consumer next true = .open next.key (primary ++ [next.notice.delta]) := by
  have recordedFloor : (⟨max cursor.position floor.position⟩ : JournalPosition) = floor := by
    cases floor
    simp [Nat.max_eq_right (Nat.le_of_lt pruned)]
  cases retryAt <;>
    simp [schedule, recoveryStep, attempt, recordedFloor, pruned, consumeJournalAppend,
      Nat.not_lt_of_ge alreadyCovered, subsequent]

end Maryk.ReceiptRecoverySchedule
