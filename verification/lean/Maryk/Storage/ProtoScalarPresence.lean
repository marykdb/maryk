import Std

namespace Maryk.ProtoScalarPresence

/-- A standard Proto3 message drops an implicitly present language-default
    scalar when it re-encodes. An explicitly present scalar keeps its tag. -/
def reencode (explicit : Bool) (protoDefault : Nat) (field : Option Nat) : Option Nat :=
  match field with
  | none => none
  | some payload => if explicit || payload != protoDefault then some payload else none

theorem explicit_presence_preserves_the_original_field (protoDefault : Nat) (field : Option Nat) :
    reencode true protoDefault field = field := by
  cases field <;> simp [reencode]

/-- Distinct absence and default states used to collide before Maryk's own
    missing-field handling could be applied. -/
theorem implicit_presence_collapses_explicit_default (protoDefault : Nat) :
    reencode false protoDefault (some protoDefault) = reencode false protoDefault none := by
  simp [reencode]

end Maryk.ProtoScalarPresence
