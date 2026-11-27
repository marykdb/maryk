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

end Maryk.RecordRevision
