import Std

namespace Maryk.HistoryRangeEvidence

/-- Revisions are encoded newest first. Equal revisions are ordered by key.
    The backend adapter supplies ranks in this composite order. -/
structure Entry where
  rank : Nat
  lifetime : Nat
  eligible : Bool
  deriving DecidableEq, BEq

def visible (rows : List Entry) : List Entry := rows.filter Entry.eligible

def unread (boundary : Nat) (rows : List Entry) : List Entry :=
  rows.filter (fun row => row.eligible && decide (boundary < row.rank))

def evidence (boundary : Nat) (first : List Entry) (later : List (List Entry)) :
    List (List Entry) := unread boundary first :: later.map visible

theorem later_ranges_are_entirely_unread (boundary : Nat) (ranges : List (List Entry))
    (later : ∀ row ∈ ranges.flatten, boundary < row.rank) :
    unread boundary ranges.flatten = (ranges.map visible).flatten := by
  induction ranges with
  | nil => rfl
  | cons head tail ih =>
    simp only [List.flatten_cons, List.map_cons, unread, List.filter_append]
    have headOrder : ∀ row ∈ head, boundary < row.rank := fun row mem =>
      later row (List.mem_append_left _ mem)
    have tailOrder : ∀ row ∈ tail.flatten, boundary < row.rank := fun row mem =>
      later row (List.mem_append_right _ mem)
    rw [← ih tailOrder]
    simp only [unread]
    congr 1
    apply List.filter_congr
    intro row mem
    simp [headOrder row mem]

/-- Decoded evidence is the ordered eligible stream through the last
    verified range, including the lookahead range. -/
theorem evidence_is_reference (boundary : Nat) (first : List Entry) (later : List (List Entry))
    (ordered : ∀ row ∈ later.flatten, boundary < row.rank) :
    (evidence boundary first later).flatten = unread boundary (first ++ later.flatten) := by
  simp only [evidence, List.flatten_cons]
  rw [← later_ranges_are_entirely_unread boundary later ordered]
  exact (List.filter_append ..).symm

theorem validated_ranges_preserve_reference (boundary : Nat) (oldFirst newFirst : List Entry)
    (oldLater newLater : List (List Entry))
    (oldOrder : ∀ row ∈ oldLater.flatten, boundary < row.rank)
    (newOrder : ∀ row ∈ newLater.flatten, boundary < row.rank)
    (verified : evidence boundary oldFirst oldLater = evidence boundary newFirst newLater) :
    unread boundary (oldFirst ++ oldLater.flatten) = unread boundary (newFirst ++ newLater.flatten) := by
  rw [← evidence_is_reference _ _ _ oldOrder, ← evidence_is_reference _ _ _ newOrder, verified]

theorem erasure_behind_boundary_preserves_evidence (boundary : Nat) (first : List Entry)
    (later : List (List Entry)) (keep : Entry → Bool)
    (keepsUnread : ∀ row ∈ first, boundary < row.rank → keep row = true) :
    evidence boundary (first.filter keep) later = evidence boundary first later := by
  simp only [evidence, unread, List.filter_filter, List.cons.injEq, and_true]
  apply List.filter_congr
  intro row mem
  by_cases after : boundary < row.rank
  · simp [after, keepsUnread row mem after]
  · simp [after]

theorem missing_unread_entry_rejects (boundary : Nat) (oldFirst newFirst : List Entry)
    (oldLater newLater : List (List Entry)) (row : Entry)
    (oldOrder : ∀ entry ∈ oldLater.flatten, boundary < entry.rank)
    (newOrder : ∀ entry ∈ newLater.flatten, boundary < entry.rank)
    (present : row ∈ oldFirst ++ oldLater.flatten) (matching : row.eligible = true)
    (after : boundary < row.rank) (missing : row ∉ newFirst ++ newLater.flatten) :
    evidence boundary oldFirst oldLater ≠ evidence boundary newFirst newLater := by
  intro verified
  have preserved := validated_ranges_preserve_reference _ _ _ _ _ oldOrder newOrder verified
  have seen : row ∈ unread boundary (oldFirst ++ oldLater.flatten) := by
    exact List.mem_filter.mpr ⟨present, by simp [matching, after]⟩
  rw [preserved] at seen
  exact missing ((List.mem_filter.mp seen).1)

/-- Verifying through the lookahead settles both the current page and the
    existence of a continuation. Older ranges can be checked when reached. -/
theorem verified_lookahead_settles_page (limit : Nat) (oldVerified newVerified oldLater newLater : List Entry)
    (verified : oldVerified = newVerified) (lookahead : limit + 1 ≤ oldVerified.length) :
    (oldVerified ++ oldLater).take limit = (newVerified ++ newLater).take limit ∧
      (oldVerified ++ oldLater).take (limit + 1) = (newVerified ++ newLater).take (limit + 1) := by
  subst newVerified
  have within : limit ≤ oldVerified.length := by omega
  simp [List.take_append_of_le_length within, List.take_append_of_le_length lookahead]

-- The same revision can sit on both sides of a range boundary in key order.
-- Checking only the range containing the cursor misses a changed lookahead.
example :
    let lastSeen : Entry := ⟨127, 1, true⟩
    let lookahead : Entry := ⟨128, 1, true⟩
    let replacement : Entry := ⟨128, 2, true⟩
    unread 127 [lastSeen] = unread 127 [] ∧
      evidence 127 [lastSeen] [[lookahead]] ≠ evidence 127 [] [[replacement]] := by decide

def resumeAfterReplay (openingGeneration currentGeneration : Nat) (events : List Entry) :
    Option (List Entry) :=
  if openingGeneration = currentGeneration then some events else none

theorem replay_generation_requires_restart (generation : Nat) (events : List Entry) :
    resumeAfterReplay generation (generation + 1) events = none := by
  simp [resumeAfterReplay]

theorem repairing_an_already_paged_entry_requires_restarting
    (boundary : Nat) (pages current : List Entry) (repaired : Entry)
    (missing : repaired ∉ pages) (passed : repaired.rank ≤ boundary)
    (restored : repaired ∈ current) (matching : repaired.eligible = true) :
    pages ++ unread boundary current ≠ current.filter (·.eligible) := by
  intro equal
  have available : repaired ∈ current.filter (·.eligible) := List.mem_filter.mpr ⟨restored, matching⟩
  rw [← equal, List.mem_append] at available
  cases available with
  | inl inPages => exact missing inPages
  | inr inSuffix =>
    have later : boundary < repaired.rank := by
      simpa [unread, matching] using (List.mem_filter.mp inSuffix).2
    exact Nat.not_lt_of_ge passed later

-- In descending revision order a new revision 40 is already behind the cursor
-- at 30. Reading the unread suffix alone cannot distinguish this replay.
example : ([50, 30, 10] : List Nat).filter (· < 30) =
    [50, 40, 30, 10].filter (· < 30) := by decide

end Maryk.HistoryRangeEvidence
