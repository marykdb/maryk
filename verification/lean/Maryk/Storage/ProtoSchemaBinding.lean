import Std

namespace Maryk.ProtoSchemaBinding

structure EnumDeclaration where
  name : String
  cases : List (Nat × String)
  deriving DecidableEq

inductive Resolution
  | emitLocal | reuseExternal | conflict
  deriving DecidableEq

def sameName (requested : EnumDeclaration) (external : List EnumDeclaration) :=
  external.filter (fun declared => declared.name == requested.name)

def resolve (requested : EnumDeclaration) (external : List EnumDeclaration) : Resolution :=
  let candidates := sameName requested external
  if candidates.isEmpty then .emitLocal
  else if candidates.all (· == requested) then .reuseExternal
  else .conflict

/-- Any reused name has an actual equivalent declaration. Inconsistent
    declarations of the same name cannot slip through the same registration. -/
theorem reuse_requires_exact_symbol_and_cases (requested : EnumDeclaration)
    (external : List EnumDeclaration) (binding : resolve requested external = .reuseExternal) :
    requested ∈ external ∧
      ∀ declared ∈ external, declared.name = requested.name → declared = requested := by
  unfold resolve at binding
  by_cases empty : (sameName requested external).isEmpty = true
  · simp [empty] at binding
  · have uniform : (sameName requested external).all (· == requested) = true := by
      by_cases allEqual : (sameName requested external).all (· == requested) = true
      · exact allEqual
      · simp [empty, allEqual] at binding
    have identical (declared : EnumDeclaration) (present : declared ∈ external)
        (named : declared.name = requested.name) : declared = requested := by
      have member : declared ∈ sameName requested external := by simp [sameName, present, named]
      exact beq_iff_eq.mp (List.all_eq_true.mp uniform declared member)
    refine ⟨?_, identical⟩
    cases candidates : sameName requested external with
    | nil => simp [candidates] at empty
    | cons head rest =>
      have first : head ∈ sameName requested external := by simp [candidates]
      have belongs : head ∈ external ∧ head.name = requested.name := by simpa [sameName] using first
      exact identical head belongs.1 belongs.2 ▸ belongs.1

example :
    resolve ⟨"Local", [(1, "READY")]⟩ [⟨"External", [(1, "READY")]⟩] = .emitLocal := by decide

example :
    resolve ⟨"State", [(1, "READY")]⟩ [⟨"State", [(2, "READY")]⟩] = .conflict := by decide

inductive Reachable (roots : List String) (embedded : String → List String) : String → Prop
  | root (name) : name ∈ roots → Reachable roots embedded name
  | member (name child) : Reachable roots embedded name → child ∈ embedded name →
      Reachable roots embedded child

/-- Emitting a closed set of message names also covers cycles and references through several models. -/
theorem every_embedded_reference_resolves (roots declarations : List String)
    (embedded : String → List String)
    (containsRoots : ∀ name ∈ roots, name ∈ declarations)
    (closed : ∀ name ∈ declarations, ∀ child ∈ embedded name, child ∈ declarations)
    (name : String) (reachable : Reachable roots embedded name) :
    name ∈ declarations := by
  induction reachable with
  | root name member => exact containsRoots name member
  | member name child _ linked parentDeclared => exact closed name parentDeclared child linked

end Maryk.ProtoSchemaBinding
