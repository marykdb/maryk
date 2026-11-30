import Std

namespace Maryk.CollectionLookup

/-- Existing native equality still provides the fast path. A miss can be retried
    at the representative read from the storage qualifier. -/
def lookup (find : Nat → Option Nat) (canonical : Nat → Nat) (requested : Nat) : Option Nat :=
  match find requested with
  | some value => some value
  | none => find (canonical requested)

theorem lookup_agrees_with_the_stored_qualifier
    (find : Nat → Option Nat) (canonical : Nat → Nat)
    (stored : ∀ key, (find key).isSome = true → canonical key = key) (requested : Nat) :
    lookup find canonical requested = find (canonical requested) := by
  cases hit : find requested with
  | none => simp [lookup, hit]
  | some value =>
    have represented := stored requested (by simp [hit])
    simp [lookup, hit, represented]

theorem same_qualifier_gives_same_lookup
    (find : Nat → Option Nat) (canonical : Nat → Nat)
    (stored : ∀ key, (find key).isSome = true → canonical key = key)
    (a b : Nat) (same : canonical a = canonical b) :
    lookup find canonical a = lookup find canonical b := by
  rw [lookup_agrees_with_the_stored_qualifier _ _ stored,
    lookup_agrees_with_the_stored_qualifier _ _ stored, same]

example :
    let find := fun key => if key == 1000 then some 42 else none
    let storedMillis := fun nanos => nanos / 1000 * 1000
    find 1234 = none ∧ lookup find storedMillis 1234 = some 42 ∧
      lookup find storedMillis 2345 = none := by decide

end Maryk.CollectionLookup
