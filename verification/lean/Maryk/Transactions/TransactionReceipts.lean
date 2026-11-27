import Std

namespace Maryk.TransactionReceipts

structure Receipt (Journal Response : Type) where
  journal : Journal
  response : Response

structure Stored (Data Journal Response : Type) where
  data : Data
  receipt : Option (Receipt Journal Response)

inductive Outcome (Response : Type) where
  | committed (response : Response)
  | mismatch
  | conflict

variable {Data Journal Response : Type} [DecidableEq Journal]

/-- One durable transaction ID. Successful execution atomically stores both
    the new data and the receipt. Receipt lookup precedes revision validation. -/
def attempt (applyJournal : Data → Journal → Data × Response) (revisionMatches : Bool)
    (journal : Journal) (state : Stored Data Journal Response) :
    Stored Data Journal Response × Outcome Response :=
  match state.receipt with
  | some stored =>
    (state, if stored.journal = journal then .committed stored.response else .mismatch)
  | none =>
    if revisionMatches then
      let (next, response) := applyJournal state.data journal
      (⟨next, some ⟨journal, response⟩⟩, .committed response)
    else (state, .conflict)

theorem first_success_records_effect_and_response (applyJournal : Data → Journal → Data × Response)
    (before : Data) (journal : Journal) :
    attempt applyJournal true journal ⟨before, none⟩ =
      let (next, response) := applyJournal before journal
      (⟨next, some ⟨journal, response⟩⟩, .committed response) := by
  simp [attempt]

theorem matching_retry_has_no_second_effect (applyJournal : Data → Journal → Data × Response)
    (revisionMatches : Bool) (journal : Journal) (receipt : Receipt Journal Response)
    (dataNow : Data) (same : receipt.journal = journal) :
    attempt applyJournal revisionMatches journal ⟨dataNow, some receipt⟩ =
      (⟨dataNow, some receipt⟩, .committed receipt.response) := by
  simp [attempt, same]

theorem conflicting_reuse_preserves_committed_state (applyJournal : Data → Journal → Data × Response)
    (revisionMatches : Bool) (journal : Journal) (receipt : Receipt Journal Response)
    (dataNow : Data) (different : receipt.journal ≠ journal) :
    attempt applyJournal revisionMatches journal ⟨dataNow, some receipt⟩ =
      (⟨dataNow, some receipt⟩, .mismatch) := by
  simp [attempt, different]

theorem stale_first_submission_has_no_effect (applyJournal : Data → Journal → Data × Response)
    (journal : Journal) (before : Data) :
    attempt applyJournal false journal ⟨before, none⟩ =
      (⟨before, none⟩, .conflict) := by
  rfl

def retryAll (applyJournal : Data → Journal → Data × Response)
    (state : Stored Data Journal Response) (requests : List (Bool × Journal)) :
    Stored Data Journal Response :=
  requests.foldl (fun current (revisionMatches, journal) =>
    (attempt applyJournal revisionMatches journal current).1) state

/-- After one successful submission, every order of racing submissions and
    retries preserves its data and receipt for the same ID. -/
theorem receipt_freezes_every_retry_prefix (applyJournal : Data → Journal → Data × Response)
    (requests : List (Bool × Journal)) (dataNow : Data) (receipt : Receipt Journal Response) :
    retryAll applyJournal ⟨dataNow, some receipt⟩ requests = ⟨dataNow, some receipt⟩ := by
  induction requests with
  | nil => rfl
  | cons request rest ih =>
    obtain ⟨revision, journal⟩ := request
    by_cases same : receipt.journal = journal
    · simpa [retryAll, List.foldl_cons, matching_retry_has_no_second_effect _ _ _ _ _ same] using ih
    · simpa [retryAll, List.foldl_cons, conflicting_reuse_preserves_committed_state _ _ _ _ _ same] using ih

theorem successful_submission_then_retries (applyJournal : Data → Journal → Data × Response)
    (before : Data) (winner : Journal) (retries : List (Bool × Journal)) :
    retryAll applyJournal ⟨before, none⟩ ((true, winner) :: retries) =
      ⟨(applyJournal before winner).1, some ⟨winner, (applyJournal before winner).2⟩⟩ := by
  show retryAll applyJournal (attempt applyJournal true winner ⟨before, none⟩).1 retries = _
  rw [first_success_records_effect_and_response]
  cases applyJournal before winner with
  | mk next result =>
    exact receipt_freezes_every_retry_prefix applyJournal retries next ⟨winner, result⟩

/-- A crash between saving the mutation and recording the receipt can expose
    a non-idempotent append twice. With an atomic receipt the retry is a read. -/
example :
    let append := fun (data : List Nat) (value : Nat) => (data ++ [value], data.length + 1)
    (attempt append true 7 ⟨[7], none⟩).1.data = [7, 7] ∧
    (attempt append false 7 ⟨[7], some ⟨7, 1⟩⟩).1.data = [7] := by decide

end Maryk.TransactionReceipts
