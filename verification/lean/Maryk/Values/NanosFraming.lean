import Std

namespace Maryk.NanosFraming

inductive Field where
  | framed (bytes : Nat)
  | legacyScalar
  deriving DecidableEq

inductive Layout where
  | taggedPair (bytes : Nat)
  | rawPair
  deriving DecidableEq

/-- The tag supplies the layout. A legacy collection explicitly gives each
    of its packed elements an unframed scalar field inside its own bound. -/
def layout : Field → Layout
  | .framed bytes => .taggedPair bytes
  | .legacyScalar => .rawPair

def legacyContextLayout (legacy : Bool) (field : Field) : Layout :=
  if legacy then .rawPair else layout field

theorem framed_layout_independent_of_legacy_context (bytes : Nat) :
    layout (.framed bytes) = .taggedPair bytes := rfl

-- Treating legacy context as a scalar layout override misclassifies a frame.
example : legacyContextLayout true (.framed 1) ≠ layout (.framed 1) := by decide

/-- Successful bytes consumed before a byte reader blocks at its end. -/
def consumed : Nat → Nat → Nat
  | 0, _ => 0
  | _ + 1, 0 => 0
  | reads + 1, remaining + 1 => 1 + consumed reads remaining

theorem consumed_within_bound (reads remaining : Nat) :
    consumed reads remaining ≤ remaining := by
  induction reads generalizing remaining with
  | zero => simp [consumed]
  | succ reads ih =>
    cases remaining with
    | zero => simp [consumed]
    | succ remaining =>
      simp only [consumed]
      have earlier := ih remaining
      omega

theorem nested_frame_does_not_cross_parent (position childLength parentEnd reads : Nat)
    (contained : position + childLength ≤ parentEnd) :
    position + consumed reads childLength ≤ position + childLength ∧
      position + consumed reads childLength ≤ parentEnd := by
  have bounded := consumed_within_bound reads childLength
  omega

/-- After any attempted reads, the bytes starting at the declared boundary
    are still the original suffix. -/
theorem following_field_is_untouched {Byte : Type} (field following : List Byte) (reads : Nat) :
    (((field ++ following).drop (consumed reads field.length)).drop
      (field.length - consumed reads field.length)) = following := by
  rw [List.drop_drop]
  have count : consumed reads field.length + (field.length - consumed reads field.length) = field.length := by
    have bounded := consumed_within_bound reads field.length
    omega
  rw [count]
  simp

theorem consumed_exact_length (length : Nat) :
    consumed length length = length := by
  induction length with
  | zero => rfl
  | succ length ih => simp [consumed, ih, Nat.add_comm]

/-- An older model can skip the whole framed field without interpreting it. -/
theorem skipping_unknown_frame_preserves_tail {Byte : Type} (field following : List Byte) :
    (field ++ following).drop (consumed field.length field.length) = following := by
  simp [consumed_exact_length]

example : consumed 2 1 = 1 := by decide

end Maryk.NanosFraming
