import Std

namespace Maryk.ExplicitKeyMigration

variable {Old New Value : Type} [DecidableEq Old] [DecidableEq New]

structure Witness (Key Value : Type) where
  key : Key
  revision : Nat
  value : Value

def rewrite (f : Old → New) (row : Witness Old Value) : Witness New Value :=
  ⟨f row.key, row.revision, row.value⟩

/-- Newest entries are first. An adapter must supply the complete retained order. -/
def findAt (rows : List (Witness Old Value)) (key : Old) (cut : Nat) :
    Option (Witness Old Value) :=
  rows.find? fun row => decide (row.key = key ∧ row.revision ≤ cut)

theorem migrated_history_resolves_at_each_cut (f : Old → New)
    (injective : ∀ {a b}, f a = f b → a = b)
    (rows : List (Witness Old Value)) (key : Old) (cut : Nat) :
    findAt (rows.map (rewrite f)) (f key) cut = (findAt rows key cut).map (rewrite f) := by
  induction rows with
  | nil => rfl
  | cons row rest ih =>
    have identity : f row.key = f key ↔ row.key = key :=
      ⟨injective, congrArg f⟩
    simp only [findAt, List.map_cons, List.find?_cons, rewrite]
    simp only [identity]
    simp only [findAt] at ih
    by_cases eligible : row.key = key ∧ row.revision ≤ cut
    · have test : decide (row.key = key ∧ row.revision ≤ cut) = true := by simp [eligible]
      rw [test]
      rfl
    · have test : decide (row.key = key ∧ row.revision ≤ cut) = false := by simp [eligible]
      rw [test]
      exact ih

/-- A dependent written at a later revision can still resolve an earlier owner. -/
theorem rewritten_reference_keeps_owner (f : Old → New)
    (injective : ∀ {a b}, f a = f b → a = b)
    (rows : List (Witness Old Value)) (owner : Old) (cut : Nat)
    (witness : Witness Old Value) (resolved : findAt rows owner cut = some witness) :
    findAt (rows.map (rewrite f)) (f owner) cut = some (rewrite f witness) := by
  simp [migrated_history_resolves_at_each_cut f injective, resolved]

omit [DecidableEq Old] [DecidableEq New] in
theorem different_owners_do_not_coalesce (f : Old → New)
    (injective : ∀ {a b}, f a = f b → a = b)
    (first second : Old) (different : first ≠ second) :
    f first ≠ f second :=
  fun equal => different (injective equal)

-- The newer row of a different owner shadows the intended reference after a collision.
example :
    let rows : List (Witness Nat Nat) := [⟨2, 20, 200⟩, ⟨1, 10, 100⟩]
    let collapse : Nat → Nat := fun _ => 0
    (findAt rows 1 20).map Witness.value = some 100 ∧
    (findAt (rows.map (rewrite collapse)) 0 20).map Witness.value = some 200 := by decide

end Maryk.ExplicitKeyMigration
