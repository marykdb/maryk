import Std

namespace Maryk.TypedAggregation

inductive StoredTypedOperand (Value : Type) where
  | discriminator (tag : Nat)
  | taggedScalar (tag : Nat) (value : Value)

inductive TypedBranchKind where
  | scalar
  | complex
  deriving DecidableEq

inductive TypedOperandError where
  | invalidStoredPayload
  deriving DecidableEq

def primaryTypedOperand {Value : Type} (requested : Nat) (field : Option (Nat × Option Value)) :
    Option Value :=
  field.bind fun (active, value) => if active = requested then value else none

def encodeTypedOperand {Value : Type} (field : Option (Nat × Option Value)) :
    Option (StoredTypedOperand Value) :=
  field.map fun (tag, value) => match value with
    | none => .discriminator tag
    | some value => .taggedScalar tag value

def readTypedOperand {Value : Type} (kind : Nat → Option TypedBranchKind) (requested : Nat)
    (field : Option (StoredTypedOperand Value)) : Except TypedOperandError (Option Value) :=
  match field with
  | none => .ok none
  | some (.discriminator active) =>
    if active ≠ requested ∧ kind active = some .complex then .ok none
    else .error .invalidStoredPayload
  | some (.taggedScalar active value) =>
    if kind active = some .scalar then .ok (if active = requested then some value else none)
    else .error .invalidStoredPayload

def wellFormedTypedField {Value : Type} (kind : Nat → Option TypedBranchKind) :
    Option (Nat × Option Value) → Prop
  | none => True
  | some (tag, none) => kind tag = some .complex
  | some (tag, some _) => kind tag = some .scalar

private theorem decoded_typed_operand_matches_primary {Value : Type}
    (kind : Nat → Option TypedBranchKind) (requested : Nat) (field : Option (Nat × Option Value))
    (requestedScalar : kind requested = some .scalar) (wellFormed : wellFormedTypedField kind field) :
    readTypedOperand kind requested (encodeTypedOperand field) = .ok (primaryTypedOperand requested field) := by
  cases field with
  | none => rfl
  | some field =>
    obtain ⟨tag, value⟩ := field
    cases value with
    | none =>
      have complexBranch : kind tag = some .complex := wellFormed
      have sibling : tag ≠ requested := by
        intro same
        subst tag
        simp [requestedScalar] at complexBranch
      simp [readTypedOperand, encodeTypedOperand, primaryTypedOperand, complexBranch, sibling]
    | some scalar =>
      have scalarBranch : kind tag = some .scalar := wellFormed
      simp [readTypedOperand, encodeTypedOperand, primaryTypedOperand, scalarBranch]

/-- A read can use a projected scalar or decode its stored fallback. Both
    produce the same exact aggregation operands, including repeated keys. -/
theorem projected_typed_aggregation_matches_primary {Key Value : Type}
    (kind : Nat → Option TypedBranchKind) (requested snapshot : Nat) (keys : List Key)
    (selected : Key → Bool) (readPrimary : Key → Nat → Option (Nat × Option Value))
    (requestedScalar : kind requested = some .scalar)
    (wellFormed : ∀ key, wellFormedTypedField kind (readPrimary key snapshot)) :
    (keys.map fun key =>
      let field := readPrimary key snapshot
      match if selected key then primaryTypedOperand requested field else none with
      | some value => Except.ok (some value)
      | none => readTypedOperand kind requested (encodeTypedOperand field)) =
      keys.map (fun key => Except.ok (primaryTypedOperand requested (readPrimary key snapshot))) := by
  apply congrArg (fun operand : Key → Except TypedOperandError (Option Value) => keys.map operand)
  funext key
  simp only [decoded_typed_operand_matches_primary kind requested _ requestedScalar (wellFormed key)]
  cases selected key <;> cases primaryTypedOperand requested (readPrimary key snapshot) <;> rfl

theorem invalid_discriminator_is_rejected {Value : Type} (kind : Nat → Option TypedBranchKind)
    (requested active : Nat) :
    readTypedOperand (Value := Value) kind requested (some (.discriminator active)) =
      .error .invalidStoredPayload ↔ active = requested ∨ kind active ≠ some .complex := by
  by_cases same : active = requested <;> by_cases complexBranch : kind active = some .complex <;>
    simp [readTypedOperand, same, complexBranch]

example :
    let kind := fun tag => if tag = 3 then some .complex else some .scalar
    ([StoredTypedOperand.taggedScalar 1 40, .discriminator 3, .taggedScalar 2 7, .taggedScalar 2 7]).map
      (fun stored => readTypedOperand kind 2 (some stored)) = [.ok none, .ok none, .ok (some 7), .ok (some 7)] := by
  rfl

end Maryk.TypedAggregation
