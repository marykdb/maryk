import Std

namespace Maryk.RecordHistoryPaging

/-- Matching at the field level models one retained qualifier. Its history
    is read newest first from the same inclusive cutoff as every other field. -/
def fieldPage (isField : α → Bool) (limit : Nat) (history : List α) : List α :=
  (history.filter isField).take limit

theorem field_page_keeps_selected_prefix (isField : α → Bool) (limit : Nat)
    (prefixRows older : List α) (within : prefixRows.length ≤ limit) :
    (fieldPage isField limit (prefixRows ++ older)).take (prefixRows.filter isField).length =
      prefixRows.filter isField := by
  have fits : (prefixRows.filter isField).length ≤ limit :=
    Nat.le_trans (List.length_filter_le ..) within
  unfold fieldPage
  rw [List.filter_append, List.take_take, Nat.min_eq_left fits, List.take_append_length]

/-- If fewer than the requested number of globally distinct revisions
    were visible, an older retained row could not have been capped away.
    The adapter supplies distinct revision sequences for each qualifier. -/
theorem omitted_row_requires_full_field_page (isField : α → Bool) (limit : Nat)
    (history : List α) (row : α) (present : row ∈ history) (matching : isField row = true)
    (missing : row ∉ fieldPage isField limit history) :
    (fieldPage isField limit history).length = limit := by
  have included : row ∈ history.filter isField := List.mem_filter.mpr ⟨present, matching⟩
  by_cases fits : (history.filter isField).length ≤ limit
  · exact False.elim (missing (by simpa [fieldPage, List.take_of_length_le fits] using included))
  · simp [fieldPage, Nat.min_eq_left (by omega : limit ≤ (history.filter isField).length)]

/-- The overlapping revision is checked against the previous page and
    consumed exactly once. A matched boundary can carry arbitrary payload. -/
def joinPage [DecidableEq α] (newer : List α) (boundary : α) : List α → Option (List α)
  | newest :: older => if boundary = newest then some (newer ++ [boundary] ++ older) else none
  | [] => none

theorem matching_overlap_consumed_once [DecidableEq α] (newer older : List α) (boundary : α) :
    joinPage newer boundary (boundary :: older) = some (newer ++ boundary :: older) := by
  simp [joinPage, List.append_assoc]

theorem changed_overlap_rejected [DecidableEq α] (newer older : List α) (expected observed : α)
    (different : expected ≠ observed) :
    joinPage newer expected (observed :: older) = none := by
  simp [joinPage, different]

theorem missing_overlap_rejected [DecidableEq α] (newer : List α) (boundary : α) :
    joinPage newer boundary [] = none := rfl

/-- An authoritative index supplies the keys even when auxiliary history was
    compacted. Fetching payloads only for the selected keys preserves the
    same sequence if all reads belong to the same accepted revision. -/
theorem selected_key_lookups_preserve_index_payloads
    {Key Payload : Type} (accept : Key → Bool) (lookup : Key → Payload)
    (rows : List (Key × Payload)) (sameRevision : ∀ row ∈ rows, lookup row.1 = row.2) :
    ((rows.map Prod.fst).filter accept).map lookup =
      (rows.filter fun row => accept row.1).map Prod.snd := by
  induction rows with
  | nil => rfl
  | cons row remaining ih =>
    have head := sameRevision row (by simp)
    have tail := ih (fun member present => sameRevision member (by simp [present]))
    by_cases accepted : accept row.1 <;> simp [accepted, head, tail]

/-- One slot is always reserved for the creation image, even if it was
    outside the newest changes in the native field pages. -/
theorem limit_reserves_creation (accepted count limit : Nat) (notFull : count < limit - accepted) :
    (accepted + count) + 1 ≤ limit := by omega

-- An exclusive continuation would miss the fact that a payload at the
-- boundary changed even though its revision number remained the same.
example : joinPage [(9, 1)] (7, 2) [(7, 3), (5, 4)] = none := by decide

end Maryk.RecordHistoryPaging
