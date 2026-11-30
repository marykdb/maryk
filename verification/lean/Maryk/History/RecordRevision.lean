import Maryk.Indexes.ScanBounds

namespace Maryk.RecordRevision

open Maryk.ScanBounds (byteRank)

def decodeCurrentRevision (creation : Nat) (marker : List UInt8) : Option Nat :=
  if marker.length = 8 ∧ creation ≤ byteRank marker then
    some (byteRank marker)
  else none

inductive CurrentRead where
  | absent
  | corruptRevision
  | visible (revision : Nat)
  deriving DecidableEq

def readCurrent (creation : Option Nat) (marker : List UInt8) : CurrentRead :=
  match creation with
  | none => .absent
  | some version => (decodeCurrentRevision version marker).elim .corruptRevision .visible

theorem visible_has_exact_current_revision (creation revision : Nat) (marker : List UInt8) :
    readCurrent (some creation) marker = .visible revision ↔
      marker.length = 8 ∧ creation ≤ revision ∧ revision = byteRank marker := by
  by_cases h : marker.length = 8 ∧ creation ≤ byteRank marker
  · simp [readCurrent, decodeCurrentRevision, h]
    constructor
    · intro equal
      exact ⟨equal ▸ h.2, equal.symm⟩
    · exact fun ⟨_, equal⟩ => equal.symm
  · simpa [readCurrent, decodeCurrentRevision, h] using
      (show ¬ (marker.length = 8 ∧ creation ≤ revision ∧ revision = byteRank marker) from
        fun ⟨width, precedes, equal⟩ => h ⟨width, equal ▸ precedes⟩)

theorem corrupt_marker_never_reports_absence (creation : Nat) (marker : List UInt8)
    (invalid : marker.length ≠ 8 ∨ byteRank marker < creation) :
    readCurrent (some creation) marker = .corruptRevision := by
  have h : ¬ (marker.length = 8 ∧ creation ≤ byteRank marker) := by omega
  simp [readCurrent, decodeCurrentRevision, h]

theorem overlong_marker_never_decodes (creation : Nat) (marker suffix : List UInt8)
    (width : marker.length = 8) (extra : suffix ≠ []) :
    readCurrent (some creation) (marker ++ suffix) = .corruptRevision := by
  have nonempty : suffix.length ≠ 0 := by simpa using extra
  apply corrupt_marker_never_reports_absence
  left
  rw [List.length_append, width]
  omega

example : readCurrent (some 1) (List.replicate 8 0) = .corruptRevision := by decide
example : readCurrent (some 1) [] = .corruptRevision := by decide
example : readCurrent none [] = .absent := by decide

/-- A historical result exposes both the deletion flag and the revision that set it. -/
def deletionAt (cutoff : Nat) : List (Nat × Bool) → Option (Nat × Bool)
  | [] => none
  | entry :: rest => if entry.1 ≤ cutoff then some entry else deletionAt cutoff rest

theorem acknowledged_delete_is_visible_at_its_revision (revision : Nat)
    (later earlier : List (Nat × Bool)) (ordered : ∀ entry ∈ later, revision < entry.1) :
    deletionAt revision (later ++ (revision, true) :: earlier) = some (revision, true) := by
  induction later with
  | nil => simp [deletionAt]
  | cons head rest ih =>
    have newer := ordered head (by simp)
    simpa [deletionAt, Nat.not_le.mpr newer] using ih (fun entry mem => ordered entry (by simp [mem]))

/-- To recover the record revision, choose the newest retained key at the
    cutoff for every qualifier, including unselected and retired ones. The
    originating payload is irrelevant to this maximum. -/
theorem newest_qualifiers_preserve_record_revision (eligible newest : List Nat)
    (sameSnapshot : ∀ revision ∈ newest, revision ∈ eligible)
    (covers : ∀ revision ∈ eligible, ∃ later ∈ newest, revision ≤ later) :
    newest.max? = eligible.max? := by
  cases h : eligible.max? with
  | none =>
    have empty := List.max?_eq_none_iff.mp h
    apply List.max?_eq_none_iff.mpr
    apply List.eq_nil_iff_forall_not_mem.mpr
    intro revision present
    simpa [empty] using sameSnapshot revision present
  | some revision =>
    obtain ⟨present, maximum⟩ := List.max?_eq_some_iff.mp h
    obtain ⟨winner, chosen, bound⟩ := covers revision present
    have winnerUpper := maximum winner (sameSnapshot winner chosen)
    have equal := Nat.le_antisymm winnerUpper bound
    apply List.max?_eq_some_iff.mpr
    exact ⟨equal ▸ chosen, fun value selected => maximum value (sameSnapshot value selected)⟩

def chargeRows : List Nat → Nat → Option Nat
  | [], _ => some 0
  | bytes :: rest, budget =>
    if bytes ≤ budget then (chargeRows rest (budget - bytes)).map (bytes + ·)
    else none

theorem row_charging_admits_exactly_the_bounded_sum (rows : List Nat) (budget : Nat) :
    chargeRows rows budget = if rows.sum ≤ budget then some rows.sum else none := by
  induction rows generalizing budget with
  | nil => simp [chargeRows]
  | cons head tail ih =>
    by_cases headFits : head ≤ budget
    · have equivalent : tail.sum ≤ budget - head ↔ head + tail.sum ≤ budget := by omega
      by_cases fits : head + tail.sum ≤ budget
      · simp [chargeRows, headFits, ih, equivalent, fits]
      · simp [chargeRows, headFits, ih, equivalent, fits]
    · have doesNotFit : ¬head + tail.sum ≤ budget := by omega
      simp [chargeRows, headFits, doesNotFit]

def chargeHistoricSnapshot (bulk visible : List Nat) (recordLeft requestLeft : Nat) : Option Nat :=
  let available := min recordLeft requestLeft
  (chargeRows bulk available).orElse (fun () => chargeRows visible available)

/-- An abandoned bulk read consumes neither the remaining request budget nor
    the record budget for the selected revision. -/
theorem discarded_history_does_not_charge_the_snapshot (bulk visible : List Nat)
    (recordLeft requestLeft : Nat) (bulkTooLarge : min recordLeft requestLeft < bulk.sum) :
    chargeHistoricSnapshot bulk visible recordLeft requestLeft =
      if visible.sum ≤ min recordLeft requestLeft then some visible.sum else none := by
  simp [chargeHistoricSnapshot, row_charging_admits_exactly_the_bounded_sum,
    Nat.not_le.mpr bulkTooLarge]

-- Collapsing two equal flags preserves visibility but changes the revision Maryk returns.
example : deletionAt 2 [(1, true)] ≠ deletionAt 2 [(2, true), (1, true)] := by decide

end Maryk.RecordRevision
