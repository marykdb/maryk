import Std

namespace Maryk.IndexOrderPlanning

structure Component where
  requested : Bool
  left : Int
  right : Int
  deriving DecidableEq

def orderedBefore : List Component → Bool
  | [] => false
  | field :: next =>
    decide (field.left < field.right) ||
      (decide (field.left = field.right) && orderedBefore next)

/-- A skipped index field is inert when the query pins it to one encoded
    value for every result row. The primary-key tie-break is a requested field. -/
theorem skip_pinned_fields_preserves_tuple_order (fields : List Component)
    (pinned : ∀ field ∈ fields, field.requested = false → field.left = field.right) :
    orderedBefore fields = orderedBefore (fields.filter Component.requested) := by
  induction fields with
  | nil => rfl
  | cons field rest ih =>
    have tailPinned := fun part found => pinned part (List.mem_cons_of_mem field found)
    have equivalent := ih tailPinned
    cases retained : field.requested with
    | false =>
      have fixed := pinned field (by simp) retained
      simp [orderedBefore, retained, fixed, equivalent]
    | true =>
      simp [orderedBefore, retained, equivalent]

def oriented (reverse : Bool) (value : Int) : Int :=
  if reverse then -value else value

/-- One scan direction either keeps or reverses all physical components.
    A property with reversed storage and a reversed index descriptor cancels. -/
theorem compose_directions (scan reversedStorage reversedDescriptor : Bool) (value : Int) :
    oriented scan (oriented reversedDescriptor (oriented reversedStorage value)) =
      oriented (scan ^^ reversedDescriptor ^^ reversedStorage) value := by
  cases scan <;> cases reversedStorage <;> cases reversedDescriptor <;> simp [oriented]

/-- Omitting a varying secondary field can put two equal requested values
    on the wrong side of their explicit primary-key tie-break. -/
example :
    let fields : List Component := [⟨true, 3, 3⟩, ⟨false, 1, 2⟩, ⟨true, 9, 4⟩]
    orderedBefore fields = true ∧ orderedBefore (fields.filter Component.requested) = false := by decide

end Maryk.IndexOrderPlanning
