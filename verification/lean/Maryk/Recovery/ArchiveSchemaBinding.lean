import Std

namespace Maryk.ArchiveSchemaBinding

/-- The state archive records the model name and major version. It uses
    unsigned field words here to isolate schema meaning from wire framing. -/
inductive Field where
  | signedZigzag
  | unsigned
  deriving DecidableEq

structure Header where
  modelName : Nat
  majorVersion : Nat
  deriving DecidableEq

structure Schema where
  header : Header
  field : Field
  deriving DecidableEq

def interpret (schema : Schema) (word : Nat) : Int :=
  match schema.field with
  | .unsigned => (word : Int)
  | .signedZigzag =>
    if word % 2 = 0 then (word / 2 : Nat) else -((word / 2 : Nat) : Int) - 1

def compatible (source target : Schema) : Bool :=
  decide (source.header = target.header ∧ source.field = target.field)

theorem accepted_schema_preserves_word_meaning (source target : Schema) (word : Nat)
    (accepted : compatible source target = true) :
    interpret source word = interpret target word := by
  simp only [compatible, decide_eq_true_eq] at accepted
  simp only [interpret, accepted.2]

def signedModel : Schema := ⟨⟨1, 1⟩, .signedZigzag⟩
def unsignedModel : Schema := ⟨⟨1, 1⟩, .unsigned⟩

/-- The same stored word and header admit two different meanings. An archive
    with this header alone cannot infer which original decoder to use. -/
example :
    signedModel.header = unsignedModel.header ∧
    interpret signedModel 7 = -4 ∧ interpret unsignedModel 7 = 7 ∧
    compatible signedModel unsignedModel = false := by decide

theorem header_only_cannot_certify_meaning
    (validate : Header → Nat → Bool) (readsSigned : validate signedModel.header 7 = true) :
    validate unsignedModel.header 7 = true ∧
      interpret signedModel 7 ≠ interpret unsignedModel 7 := by
  exact ⟨readsSigned, by decide⟩

/-- The server binds each advertised session identifier to a fixed decoder. -/
def remoteAdmission (decoders : Nat → Schema) (advertised serving : Nat)
    (source : Schema) : Bool :=
  if advertised = serving then compatible source (decoders advertised) else false

theorem remote_admission_preserves_meaning (decoders : Nat → Schema)
    (advertised serving : Nat) (source : Schema) (word : Nat)
    (accepted : remoteAdmission decoders advertised serving source = true) :
    interpret source word = interpret (decoders serving) word := by
  by_cases same : advertised = serving
  · subst serving
    exact accepted_schema_preserves_word_meaning source (decoders advertised) word
      (by simpa [remoteAdmission] using accepted)
  · simp [remoteAdmission, same] at accepted

/-- A required scalar in a lossless decoder must have one wire assignment. -/
def decodeScalar (schema : Schema) : List Nat → Option Int
  | [word] => some (interpret schema word)
  | _ => none

theorem accepted_scalar_has_one_wire_assignment (schema : Schema) (words : List Nat) (value : Int)
    (accepted : decodeScalar schema words = some value) :
    ∃ word, words = [word] ∧ interpret schema word = value := by
  cases words with
  | nil => simp [decodeScalar] at accepted
  | cons word rest =>
    cases rest with
    | nil => exact ⟨word, rfl, by simpa [decodeScalar] using accepted⟩
    | cons _ _ => simp [decodeScalar] at accepted

/-- Creation verification writes the fixed-width keys first, then their revisions. -/
def encodeCreationBatch (entries : List (Nat × Nat)) : List Nat × List Nat :=
  entries.unzip

def decodeCreationBatch (payload : List Nat × List Nat) : List (Nat × Nat) :=
  List.zip payload.1 payload.2

theorem creation_batch_preserves_key_revision_pairs (entries : List (Nat × Nat)) :
    decodeCreationBatch (encodeCreationBatch entries) = entries :=
  List.zip_unzip entries

-- Independent map views can contain the right keys and versions in different orders.
example : decodeCreationBatch ([1, 2], [30, 20]) ≠ [(1, 20), (2, 30)] := by decide

end Maryk.ArchiveSchemaBinding
