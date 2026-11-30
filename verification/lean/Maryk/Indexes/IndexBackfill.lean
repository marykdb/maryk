import Std

namespace Maryk.IndexBackfill

inductive IndexPlan where
  | field (property : Nat)
  | withFallback
  | alternative (left right : IndexPlan)
  | tuple (left right : IndexPlan)

def canEmit : IndexPlan → (Nat → Bool) → Bool
  | .field property, available => available property
  | .withFallback, _ => true
  | .alternative left right, available => canEmit left available || canEmit right available
  | .tuple left right, available => canEmit left available && canEmit right available

/-- Each field physically present in an older primary row belongs to the
    stored schema. An emitting row therefore requires backfill for this plan. -/
theorem prior_row_requires_backfill (plan : IndexPlan) (row storedSchema : Nat → Bool)
    (covered : ∀ property, row property = true → storedSchema property = true)
    (emits : canEmit plan row = true) : canEmit plan storedSchema = true := by
  induction plan with
  | field property => exact covered property emits
  | withFallback => rfl
  | alternative left right ihLeft ihRight =>
    rw [canEmit, Bool.or_eq_true] at emits ⊢
    exact emits.elim (Or.inl ∘ ihLeft) (Or.inr ∘ ihRight)
  | tuple left right ihLeft ihRight =>
    rw [canEmit, Bool.and_eq_true] at emits ⊢
    exact ⟨ihLeft emits.1, ihRight emits.2⟩

example : canEmit (.alternative (.field 0) (.field 1)) (· == 0) = true := by decide
example : canEmit (.tuple (.field 0) .withFallback) (· == 0) = true := by decide

/-- The fallback is part of the stored entry even when the reference framing
    is unchanged. Comparing only the descriptor misses the empty field. -/
theorem fallback_encoding_preserved_at_every_record {Bytes : Type} (before after : Bytes) :
    (∀ field : Option Bytes, field.getD before = field.getD after) ↔ before = after := by
  constructor
  · intro equal
    exact equal none
  · intro equal
    subst after
    intro field
    rfl

def replaceScope {α : Type} (scopeOf : α → Nat) (scope : Nat) (old rebuilt : List α) : List α :=
  old.filter (fun entry => scopeOf entry != scope) ++ rebuilt

theorem replaced_descriptor_contains_exact_rebuilt_rows {α : Type} (scopeOf : α → Nat) (scope : Nat)
    (old rebuilt : List α) (same : ∀ entry ∈ rebuilt, scopeOf entry = scope) :
    (replaceScope scopeOf scope old rebuilt).filter (fun entry => scopeOf entry == scope) = rebuilt := by
  simp only [replaceScope, List.filter_append, List.filter_filter]
  have retained : old.filter (fun entry => (scopeOf entry != scope) && (scopeOf entry == scope)) = [] := by
    simp
  have written : rebuilt.filter (fun entry => scopeOf entry == scope) = rebuilt :=
    List.filter_eq_self.mpr fun entry member => beq_iff_eq.mpr (same entry member)
  simp [Bool.and_comm, retained, written]

end Maryk.IndexBackfill
