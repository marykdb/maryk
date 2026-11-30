import Std

namespace Maryk.SchemaReservations

/-- Id can be a numeric storage index or a property name/alias. -/
structure Schema (Id : Type) where
  active : Id → Bool
  reserved : Id → Bool

variable {Id Value : Type}

structure Compatible (source target : Schema Id) : Prop where
  keepReserved : ∀ id, source.reserved id = true → target.reserved id = true
  retire : ∀ id, source.active id = true → target.active id = false →
    target.reserved id = true
  disjoint : ∀ id, target.reserved id = true → target.active id = false

inductive Evolution : Schema Id → Schema Id → Prop where
  | stay (schema) : Evolution schema schema
  | next {source current target} : Evolution source current → Compatible current target →
      Evolution source target

def storedValue (schema : Schema Id) (stored : Id → Option Value) (id : Id) : Option Value :=
  if schema.active id then stored id else none

theorem reservations_survive {source target : Schema Id} (chain : Evolution source target)
    (id : Id) (reserved : source.reserved id = true) : target.reserved id = true := by
  induction chain with
  | stay => exact reserved
  | next _ step ih => exact step.keepReserved id ih

theorem retired_stays_inactive {source retirement target : Schema Id}
    (step : Compatible source retirement) (later : Evolution retirement target)
    (id : Id) (wasActive : source.active id = true) (removed : retirement.active id = false) :
    target.active id = false := by
  have reserved := step.retire id wasActive removed
  cases later with
  | stay => exact removed
  | next prior last => exact last.disjoint id (last.keepReserved id (reservations_survive prior id reserved))

theorem retained_retired_value_is_hidden {source retirement target : Schema Id}
    (step : Compatible source retirement) (later : Evolution retirement target)
    (id : Id) (wasActive : source.active id = true) (removed : retirement.active id = false)
    (stored : Id → Option Value) :
    storedValue target stored id = none := by
  simp [storedValue, retired_stays_inactive step later id wasActive removed]

/-- A stored qualifier that has no active definition is skippable only if reserved. -/
def decodeField (schema : Schema Id) (id : Id) (value : Value) : Except Id (Option Value) :=
  if schema.reserved id then .ok none
  else if schema.active id then .ok (some value)
  else .error id

/-- Check the active definition first. Only inactive identifiers need a reservation lookup. -/
def decodeActiveFieldFirst (schema : Schema Id) (id : Id) (value : Value) : Except Id (Option Value) :=
  if schema.active id then .ok (some value)
  else if schema.reserved id then .ok none
  else .error id

/-- Disjoint active and reserved identifiers are required by registered schemas. -/
theorem active_first_matches_reserved_first (schema : Schema Id)
    (disjoint : ∀ id, schema.reserved id = true → schema.active id = false)
    (id : Id) (value : Value) : decodeActiveFieldFirst schema id value = decodeField schema id value := by
  cases reserved : schema.reserved id with
  | false => cases active : schema.active id <;> simp [decodeActiveFieldFirst, decodeField, reserved, active]
  | true => simp [decodeActiveFieldFirst, decodeField, reserved, disjoint id reserved]

theorem retained_qualifier_is_skipped {source target : Schema Id}
    (chain : Evolution source target) (id : Id) (reserved : source.reserved id = true)
    (value : Value) : decodeField target id value = .ok none := by
  simp [decodeField, reservations_survive chain id reserved]

theorem unknown_qualifier_is_rejected (schema : Schema Id) (id : Id)
    (active : schema.active id = false) (reserved : schema.reserved id = false)
    (value : Value) : decodeField schema id value = .error id := by
  simp [decodeField, active, reserved]

/-- A default used by a typed accessor does not populate the raw stored view. -/
def typedValue (schema : Schema Id) (stored : Id → Option Value) (id : Id)
    (defaultValue : Option Value) : Option Value :=
  if schema.active id then (storedValue schema stored id).or defaultValue else none

theorem new_field_default_leaves_raw_value_absent (schema : Schema Id)
    (stored : Id → Option Value) (id : Id) (defaultValue : Option Value)
    (active : schema.active id = true) (fresh : stored id = none) :
    storedValue schema stored id = none ∧ typedValue schema stored id defaultValue = defaultValue := by
  simp [storedValue, typedValue, active, fresh]

theorem default_preserves_present_value (schema : Schema Id) (stored : Id → Option Value)
    (id : Id) (value : Value) (defaultValue : Option Value)
    (active : schema.active id = true) (present : stored id = some value) :
    typedValue schema stored id defaultValue = some value := by
  simp [storedValue, typedValue, active, present]

private def original : Schema Nat := ⟨(· == 2), fun _ => false⟩
private def retired : Schema Nat := ⟨fun _ => false, (· == 2)⟩
private def reused : Schema Nat := ⟨(· == 2), fun _ => false⟩
private def stored (id : Nat) : Option Nat := if id = 2 then some 42 else none

-- Checking only the current active fields sees an optional addition.
def checksActiveRetirements (source target : Schema Id) : Prop :=
  ∀ id, source.active id = true → target.active id = false → target.reserved id = true

example : Compatible original retired := by
  constructor <;> simp [original, retired]

example : checksActiveRetirements retired reused := by
  simp [checksActiveRetirements, retired]

example : ¬ Compatible retired reused := by
  intro step
  have kept := step.keepReserved 2 (by decide)
  contradiction

example : storedValue retired stored 2 = none ∧ storedValue reused stored 2 = some 42 := by decide

end Maryk.SchemaReservations
