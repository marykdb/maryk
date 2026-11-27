import Std

namespace Maryk.MigrationPublication

/-- The serialized root and canonical dependency bytes remain distinct.
    The digest adapter is assumed to distinguish the schemas in use. -/
def frame (root dependencies : List Nat) : List Nat :=
  root.length :: root ++ dependencies.length :: dependencies

theorem framed_fields_have_unique_boundaries (a b c d : List Nat) (same : frame a b = frame c d) :
    a = c ∧ b = d := by
  have headers := List.cons.inj same
  have root : a = c := by
    have rootPrefix := congrArg (List.take a.length) headers.2
    simpa [headers.1] using rootPrefix
  subst c
  exact ⟨rfl, (List.cons.inj (List.append_cancel_left headers.2)).2⟩

structure Schema where
  root : Nat
  dependencies : Nat
  deriving DecidableEq

/-- For a current marker the caller has already checked model name,
    transition ID, phase, status, and the published version. -/
def mayClear (recorded configured published : Schema) : Bool :=
  decide (recorded = configured ∧ recorded = published)

theorem clear_requires_the_exact_published_target (recorded configured published : Schema)
    (clears : mayClear recorded configured published = true) : configured = published := by
  simp only [mayClear, decide_eq_true_eq] at clears
  exact clears.1.symm.trans clears.2

theorem matching_target_allows_clear (target : Schema) : mayClear target target target = true := by
  simp [mayClear]

-- An unchanged root header does not establish that the dependency graph was published.
example : mayClear ⟨1, 2⟩ ⟨1, 2⟩ ⟨1, 3⟩ = false := by decide

end Maryk.MigrationPublication
