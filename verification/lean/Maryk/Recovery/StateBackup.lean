import Std

namespace Maryk.StateBackup

set_option autoImplicit false

structure StateRow (Payload : Type) where
  model : Nat
  key : Nat
  creation : Nat
  revision : Nat
  softDeleted : Bool
  payload : Payload
  allocations : List (Nat × Nat)
  deriving DecidableEq

structure PageRead where
  snapshot : Nat
  size : Nat
  deriving DecidableEq

def capturePages {Payload : Type} (primary : Nat → List (StateRow Payload))
    (offset : Nat) : List PageRead → List (List (StateRow Payload))
  | [] => []
  | page :: rest =>
    ((primary page.snapshot).drop offset).take page.size ::
      capturePages primary (offset + page.size) rest

private theorem stable_pages_partition_snapshot {Payload : Type}
    (primary : Nat → List (StateRow Payload)) (opening offset : Nat) (reads : List PageRead)
    (stable : ∀ page ∈ reads, page.snapshot = opening) :
    (capturePages primary offset reads).flatten =
      ((primary opening).drop offset).take (reads.map PageRead.size).sum := by
  induction reads generalizing offset with
  | nil => rfl
  | cons page rest ih =>
    have here := stable page (by simp)
    have tail := fun read member => stable read (List.mem_cons_of_mem page member)
    simp only [capturePages, here, List.flatten_cons, List.map_cons, List.sum_cons, ih _ tail]
    rw [← List.drop_drop, ← List.take_add]

def publishCapture {Payload Token : Type} [DecidableEq Token] (token : Nat → Token)
    (primary : Nat → List (StateRow Payload)) (opening finalRead : Nat) (reads : List PageRead) :
    Option (List (List (StateRow Payload))) :=
  if token opening = token finalRead ∧ reads.all (fun page => decide (token page.snapshot = token opening)) then
    some (capturePages primary 0 reads)
  else none

theorem published_archive_is_one_primary_snapshot {Payload Token : Type} [DecidableEq Token]
    (token : Nat → Token) (noReuse : Function.Injective token)
    (primary : Nat → List (StateRow Payload)) (opening finalRead : Nat) (reads : List PageRead)
    (batches : List (List (StateRow Payload)))
    (covers : (primary opening).length ≤ (reads.map PageRead.size).sum)
    (published : publishCapture token primary opening finalRead reads = some batches) :
    batches.flatten = primary opening := by
  unfold publishCapture at published
  split at published
  · rename_i validated
    cases published
    have stable : ∀ page ∈ reads, page.snapshot = opening := by
      intro page member
      exact noReuse (of_decide_eq_true ((List.all_eq_true.mp validated.2) page member))
    simpa [List.take_of_length_le covers] using stable_pages_partition_snapshot primary opening 0 reads stable
  · contradiction

theorem changed_final_revision_prevents_publication {Payload Token : Type} [DecidableEq Token]
    (token : Nat → Token) (primary : Nat → List (StateRow Payload)) (opening finalRead : Nat)
    (reads : List PageRead) (changed : token opening ≠ token finalRead) :
    publishCapture token primary opening finalRead reads = none := by
  simp [publishCapture, changed]

theorem changed_page_revision_prevents_publication {Payload Token : Type} [DecidableEq Token]
    (token : Nat → Token) (primary : Nat → List (StateRow Payload)) (opening finalRead : Nat)
    (reads : List PageRead) (page : PageRead) (found : page ∈ reads)
    (changed : token page.snapshot ≠ token opening) :
    publishCapture token primary opening finalRead reads = none := by
  have unstable : ¬reads.all (fun read => decide (token read.snapshot = token opening)) = true := by
    intro stable
    exact changed (of_decide_eq_true (List.all_eq_true.mp stable page found))
  simp [publishCapture, unstable]

inductive Frame (Payload : Type)
  | records (batch : List (StateRow Payload))
  | invalid
  | complete

structure RestoreResult (Payload : Type) where
  rows : List (StateRow Payload)
  complete : Bool
  deriving DecidableEq

/-- A verified batch is installed atomically. Success additionally needs
    the completion frame followed by end of input. -/
def restore {Payload : Type} (admit : List (StateRow Payload) → Bool)
    (committed : List (StateRow Payload)) : List (Frame Payload) → RestoreResult Payload
  | [] => ⟨committed, false⟩
  | [.complete] => ⟨committed, true⟩
  | .complete :: _ :: _ | .invalid :: _ => ⟨committed, false⟩
  | .records batch :: rest =>
    if admit batch then restore admit (committed ++ batch) rest else ⟨committed, false⟩

theorem restore_reaches_suffix_with_exact_prefix {Payload : Type}
    (admit : List (StateRow Payload) → Bool) (committed : List (StateRow Payload))
    (accepted : List (List (StateRow Payload))) (suffix : List (Frame Payload))
    (valid : ∀ batch ∈ accepted, admit batch = true) :
    restore admit committed (accepted.map Frame.records ++ suffix) =
      restore admit (committed ++ accepted.flatten) suffix := by
  induction accepted generalizing committed with
  | nil => simp
  | cons batch rest ih =>
    have head := valid batch (by simp)
    have tail := fun group member => valid group (List.mem_cons_of_mem batch member)
    simp [restore, head, ih _ tail, List.append_assoc]

theorem corrupt_or_rejected_batch_leaves_only_committed_prefix {Payload : Type}
    (admit : List (StateRow Payload) → Bool) (committed rejected : List (StateRow Payload))
    (accepted : List (List (StateRow Payload))) (rest : List (Frame Payload))
    (valid : ∀ batch ∈ accepted, admit batch = true) (invalid : admit rejected = false) :
    restore admit committed (accepted.map Frame.records ++ .invalid :: rest) =
        ⟨committed ++ accepted.flatten, false⟩ ∧
      restore admit committed (accepted.map Frame.records ++ .records rejected :: rest) =
        ⟨committed ++ accepted.flatten, false⟩ := by
  constructor <;> rw [restore_reaches_suffix_with_exact_prefix _ _ _ _ valid] <;> simp [restore, invalid]

theorem missing_completion_reports_failure_after_valid_batches {Payload : Type}
    (admit : List (StateRow Payload) → Bool) (accepted : List (List (StateRow Payload)))
    (valid : ∀ batch ∈ accepted, admit batch = true) :
    restore admit [] (accepted.map Frame.records) = ⟨accepted.flatten, false⟩ := by
  rw [← List.append_nil (accepted.map Frame.records), restore_reaches_suffix_with_exact_prefix _ _ _ _ valid]
  simp [restore]

theorem restore_reconstructs_published_snapshot {Payload Token : Type} [DecidableEq Token]
    (token : Nat → Token) (noReuse : Function.Injective token)
    (primary : Nat → List (StateRow Payload)) (opening finalRead : Nat) (reads : List PageRead)
    (batches : List (List (StateRow Payload)))
    (covers : (primary opening).length ≤ (reads.map PageRead.size).sum)
    (published : publishCapture token primary opening finalRead reads = some batches)
    (admit : List (StateRow Payload) → Bool) (valid : ∀ batch ∈ batches, admit batch = true) :
    restore admit [] (batches.map Frame.records ++ [.complete]) = ⟨primary opening, true⟩ := by
  rw [restore_reaches_suffix_with_exact_prefix _ _ _ _ valid]
  simp [restore, published_archive_is_one_primary_snapshot token noReuse primary opening finalRead reads
    batches covers published]

private def left : StateRow Nat := ⟨1, 1, 2, 3, false, 17, [(1, 9)]⟩
private def right : StateRow Nat := ⟨2, 1, 4, 7, true, 24, []⟩

def nextAllocation {Payload : Type} (ceiling reference : Nat) (row : StateRow Payload) : Option Nat :=
  let maximum := ((row.allocations.find? fun entry => entry.1 == reference).map Prod.snd).getD 0
  if maximum < ceiling then some (maximum + 1) else none

theorem restored_row_keeps_the_next_allocation {Payload : Type} (row : StateRow Payload)
    (ceiling reference : Nat) (admit : List (StateRow Payload) → Bool) (valid : admit [row] = true) :
    (restore admit [] [.records [row], .complete]).rows.head?.bind (nextAllocation ceiling reference) =
      nextAllocation ceiling reference row := by
  simp [restore, valid]

example : nextAllocation 10 1 left = some 10 ∧ nextAllocation 9 1 left = none := by decide
example : publishCapture id (fun _ => [left, right]) 0 1 [⟨0, 1⟩, ⟨1, 1⟩] = none := by decide
example : restore (fun _ => true) [] [.records [left], .invalid, .records [right], .complete] =
    ⟨[left], false⟩ := by decide
example : restore (fun _ => true) [] [.records [left], .records [right]] = ⟨[left, right], false⟩ := by decide
example : restore (fun _ => true) [] [.records [left], .complete, .records [right]] = ⟨[left], false⟩ := by decide

end Maryk.StateBackup
