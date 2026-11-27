import Std

namespace Maryk.PhysicalRestorePublication

inductive Phase
  | absent | guarded | destinationCreated | nativeRestored | metadataSynced | published
  deriving DecidableEq

inductive OpenResult
  | absent | blocked | restored
  deriving DecidableEq

def openAfterRestart : Phase → OpenResult
  | .absent => .absent
  | .published => .restored
  | _ => .blocked

def advance : Phase → Phase
  | .absent => .guarded
  | .guarded => .destinationCreated
  | .destinationCreated => .nativeRestored
  | .nativeRestored => .metadataSynced
  | .metadataSynced | .published => .published

theorem only_synced_restore_can_become_openable (phase : Phase)
    (notYet : openAfterRestart phase ≠ .restored)
    (opened : openAfterRestart (advance phase) = .restored) :
    phase = .metadataSynced := by
  cases phase <;> simp_all [openAfterRestart, advance]

theorem interrupted_destination_remains_blocked (phase : Phase)
    (started : phase ≠ .absent) (unfinished : phase ≠ .published) :
    openAfterRestart phase = .blocked := by
  cases phase <;> simp_all [openAfterRestart]

-- Before the sibling guard existed the empty destination could open as a fresh store.
def oldCanOpen : Phase → Bool
  | .destinationCreated | .published => true
  | _ => false

example : oldCanOpen .destinationCreated = true := by decide
example : openAfterRestart .destinationCreated = .blocked := by decide

end Maryk.PhysicalRestorePublication
