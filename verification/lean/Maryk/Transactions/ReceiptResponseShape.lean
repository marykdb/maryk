import Std

namespace Maryk.ReceiptResponseShape

inductive MutationKind
  | add | change | delete
  deriving DecidableEq, BEq

structure Expected where
  model : Nat
  kind : MutationKind
  /-- A known key is available for explicit Add slots. -/
  slots : List (Option Nat)

structure ReplySlot where
  success : Bool
  key : Option Nat

structure Reply where
  model : Nat
  kind : MutationKind
  slots : List ReplySlot

def slotMatches (expected : Option Nat) (actual : ReplySlot) : Bool :=
  actual.success && (expected.isNone || expected == actual.key)

def modelReplyMatches (expected : Expected) (actual : Reply) : Bool :=
  expected.model == actual.model && decide (expected.kind = actual.kind) &&
    expected.slots.length == actual.slots.length &&
    (expected.slots.zip actual.slots).all (fun (slot, reply) => slotMatches slot reply)

def receiptMatches (expected : List Expected) (actual : List Reply) : Bool :=
  expected.length == actual.length &&
    (expected.zip actual).all (fun (mutation, reply) => modelReplyMatches mutation reply)

theorem accepted_receipt_has_every_position (expected : List Expected) (actual : List Reply)
    (accepted : receiptMatches expected actual = true) :
    expected.length = actual.length ∧
      (∀ entry ∈ expected.zip actual, modelReplyMatches entry.1 entry.2 = true) := by
  simpa [receiptMatches, List.all_eq_true] using accepted

theorem accepted_member_has_every_success_slot (expected : Expected) (actual : Reply)
    (accepted : modelReplyMatches expected actual = true) :
    expected.model = actual.model ∧ expected.kind = actual.kind ∧ expected.slots.length = actual.slots.length ∧
      (∀ entry ∈ expected.slots.zip actual.slots, slotMatches entry.1 entry.2 = true) := by
  simpa [modelReplyMatches, List.all_eq_true, and_assoc, beq_iff_eq] using accepted

theorem accepted_explicit_key_cannot_redirect (expected : Nat) (actual : ReplySlot)
    (accepted : slotMatches (some expected) actual = true) :
    actual.success = true ∧ actual.key = some expected := by
  have exactKey : actual.success = true ∧ some expected = actual.key := by simpa [slotMatches] using accepted
  exact ⟨exactKey.1, exactKey.2.symm⟩

theorem incomplete_prefix_is_rejected (expected : List Expected) (actual : List Reply)
    (complete : expected.length = actual.length) (prefixLength : Nat) (short : prefixLength < expected.length) :
    receiptMatches expected (actual.take prefixLength) = false := by
  have different : expected.length ≠ min prefixLength actual.length := by omega
  simp [receiptMatches, different]

example :
    let expected : List Expected := [⟨1, .add, [some 7]⟩, ⟨1, .add, [some 8]⟩]
    let correct : List Reply := [⟨1, .add, [⟨true, some 7⟩]⟩, ⟨1, .add, [⟨true, some 8⟩]⟩]
    receiptMatches expected correct = true ∧ receiptMatches expected correct.reverse = false := by decide

end Maryk.ReceiptResponseShape
