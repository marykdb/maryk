import Std

namespace Maryk.RecordKeyComponents

/-- Each part is either protected by ordinary property validation, or compared explicitly.
    A missing optional value is distinguishable from a present empty byte string. -/
structure Part (Row : Type) where
  guarded : Bool
  encode : Row → Option (List UInt8)

def components (parts : List (Part Row)) (row : Row) :=
  parts.map (fun part => part.encode row)

def capture (parts : List (Part Row)) (row : Row) :=
  components (parts.filter Part.guarded) row

/-- Capturing just the remaining fields is sufficient for a composite key, provided the
    ordinary validators really preserve every field omitted from the capture. -/
theorem accepted_edit_preserves_components {before after : Row} (parts : List (Part Row))
    (stable : ∀ p ∈ parts, p.guarded = false → p.encode before = p.encode after)
    (checked : capture parts before = capture parts after) :
    components parts before = components parts after := by
  induction parts with
  | nil => rfl
  | cons p rest ih =>
    have stableRest : ∀ q ∈ rest, q.guarded = false → q.encode before = q.encode after :=
      fun q h => stable q (List.mem_cons_of_mem p h)
    cases h : p.guarded with
    | false =>
      have tail := ih stableRest (by simpa [capture, h] using checked)
      simp [components, stable p (by simp) h] at tail ⊢
      exact tail
    | true =>
      have both : p.encode before = p.encode after ∧ capture rest before = capture rest after := by
        simpa [capture, components, h] using checked
      have tail := ih stableRest both.2
      simpa [components, both.1] using congrArg (List.cons (p.encode after)) tail

/-- A direct, editable reference cannot be omitted just because it has no parent property. -/
example :
    let parts : List (Part UInt8) := [⟨false, fun owner => some [owner]⟩]
    capture parts 1 = capture parts 2 ∧ components parts 1 ≠ components parts 2 := by decide

end Maryk.RecordKeyComponents
