import Std

namespace Maryk.JournalAdditionMetadata

structure Metadata where
  creation : Nat
  head : Nat
  deleted : Bool
  deriving DecidableEq

/-- Decoding a journal row has the header's head and the snapshot's creation metadata. -/
def decode (head : Nat) (snapshot : Metadata) : Option Metadata :=
  if snapshot.creation ≤ snapshot.head ∧ snapshot.head = head then some snapshot else none

def encode (event snapshot : Metadata) : Option (Nat × Metadata) :=
  if snapshot = event ∧ snapshot.creation ≤ snapshot.head then some (event.head, snapshot) else none

theorem accepted_addition_retains_its_event (event snapshot : Metadata) (head : Nat)
    (stored : Metadata) (accepted : encode event snapshot = some (head, stored)) :
    decode head stored = some event := by
  simp only [encode] at accepted
  split at accepted
  · rename_i same
    have fields := Option.some.inj accepted
    obtain ⟨rfl, rfl⟩ := Prod.mk.inj fields
    have ordered : event.creation ≤ event.head := same.1 ▸ same.2
    simp [decode, same.1, ordered]
  · contradiction

-- An earlier creation is valid for a replicated snapshot, but cannot replace
-- an independent creation revision supplied by the writer.
example :
    encode ⟨19, 20, false⟩ ⟨19, 20, false⟩ = some (20, ⟨19, 20, false⟩) ∧
    encode ⟨20, 20, false⟩ ⟨19, 20, false⟩ = none ∧
    decode 20 ⟨19, 20, false⟩ = some ⟨19, 20, false⟩ := by decide

end Maryk.JournalAdditionMetadata
