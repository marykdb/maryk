import Std

namespace Maryk.RequestFieldBinding

/-- One named field, with any list, map, or type selectors before the next named field. -/
structure Qualifier where
  index : Nat
  selectors : List Nat
  deriving DecidableEq

structure Field where
  definitionId : Nat
  qualifier : Qualifier
  deriving DecidableEq

structure Binding where
  definitionId : Nat
  nextModel : Nat

/-- The numeric decoder resolves one field and its selectors in the current model.
    The next field is interpreted in the resulting embedded or referenced model. -/
abbrev Schemas := Nat → Qualifier → Option Binding

def encodePath (schemas : Schemas) (model : Nat) : List Field → Option (List Qualifier)
  | [] => some []
  | field :: rest => do
    let binding ← schemas model field.qualifier
    if binding.definitionId = field.definitionId then
      return field.qualifier :: (← encodePath schemas binding.nextModel rest)
    else none

def decodePath (schemas : Schemas) (model : Nat) : List Qualifier → Option (List Field)
  | [] => some []
  | q :: rest => do
    let binding ← schemas model q
    return ⟨binding.definitionId, q⟩ :: (← decodePath schemas binding.nextModel rest)

theorem accepted_path_round_trips (schemas : Schemas) (model : Nat) (fields : List Field)
    (wire : List Qualifier) (accepted : encodePath schemas model fields = some wire) :
    decodePath schemas model wire = some fields := by
  induction fields generalizing model wire with
  | nil =>
    simp [encodePath] at accepted
    subst wire
    rfl
  | cons field rest ih =>
    cases step : schemas model field.qualifier with
    | none => simp [encodePath, step] at accepted
    | some binding =>
      by_cases own : binding.definitionId = field.definitionId
      · cases tail : encodePath schemas binding.nextModel rest with
        | none => simp [encodePath, step, own, tail] at accepted
        | some qs =>
          simp [encodePath, step, own, tail] at accepted
          subst wire
          simp [decodePath, step, own, ih binding.nextModel qs tail]
      · simp [encodePath, step, own] at accepted

/-- An independently decoded path supplies exactly the field identities required by the encoder. -/
theorem decoded_path_is_accepted (schemas : Schemas) (model : Nat) (wire : List Qualifier)
    (fields : List Field) (decoded : decodePath schemas model wire = some fields) :
    encodePath schemas model fields = some wire := by
  induction wire generalizing model fields with
  | nil =>
    simp [decodePath] at decoded
    subst fields
    rfl
  | cons q rest ih =>
    cases step : schemas model q with
    | none => simp [decodePath, step] at decoded
    | some binding =>
      cases tail : decodePath schemas binding.nextModel rest with
      | none => simp [decodePath, step, tail] at decoded
      | some restFields =>
        simp [decodePath, step, tail] at decoded
        subst fields
        simp [encodePath, step, ih binding.nextModel restFields tail]

/-- Every operand, including repeats, uses the field identities the caller supplied. -/
theorem accepted_request_round_trips (schemas : Schemas) (model : Nat) (paths : List (List Field))
    (wire : List (List Qualifier)) (accepted : paths.mapM (encodePath schemas model) = some wire) :
    wire.mapM (decodePath schemas model) = some paths := by
  induction paths generalizing wire with
  | nil => simp_all
  | cons head tail ih =>
    cases first : encodePath schemas model head with
    | none => simp [first] at accepted
    | some qs =>
      cases rest : tail.mapM (encodePath schemas model) with
      | none => simp [first, rest] at accepted
      | some restWire =>
        simp [first, rest] at accepted
        subst wire
        simp [accepted_path_round_trips schemas model head qs first, ih restWire rest]

theorem decoded_request_is_accepted (schemas : Schemas) (model : Nat) (wire : List (List Qualifier))
    (paths : List (List Field)) (decoded : wire.mapM (decodePath schemas model) = some paths) :
    paths.mapM (encodePath schemas model) = some wire := by
  induction wire generalizing paths with
  | nil => simp_all
  | cons head tail ih =>
    cases first : decodePath schemas model head with
    | none => simp [first] at decoded
    | some fields =>
      cases rest : tail.mapM (decodePath schemas model) with
      | none => simp [first, rest] at decoded
      | some restPaths =>
        simp [first, rest] at decoded
        subst paths
        simp [decoded_path_is_accepted schemas model head fields first, ih restPaths rest]

/-- Encoding preserves every operand's field identity and accepts every successfully decoded request. -/
theorem request_encoding_iff_decoding (schemas : Schemas) (model : Nat) (paths : List (List Field))
    (wire : List (List Qualifier)) :
    paths.mapM (encodePath schemas model) = some wire ↔
      wire.mapM (decodePath schemas model) = some paths :=
  ⟨accepted_request_round_trips schemas model paths wire, decoded_request_is_accepted schemas model wire paths⟩

private def catalog : Schemas := fun model q =>
  match model, q.index with
  | 0, 1 => some ⟨10, 0⟩  -- book.title
  | 0, 2 => some ⟨20, 1⟩  -- book.details
  | 1, 1 => some ⟨30, 0⟩  -- details.label
  | _, _ => none

private def details : Field := ⟨20, ⟨2, []⟩⟩
private def title : Field := ⟨10, ⟨1, []⟩⟩
private def label : Field := ⟨30, ⟨1, []⟩⟩

example : encodePath catalog 0 [label] = none := by decide
example : encodePath catalog 0 [details, title] = none ∧
    decodePath catalog 0 [details.qualifier, title.qualifier] = some [details, label] := by decide

end Maryk.RequestFieldBinding
