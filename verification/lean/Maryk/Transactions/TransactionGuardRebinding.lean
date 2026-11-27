import Std

namespace Maryk.TransactionGuardRebinding

structure Identity where
  model : Nat
  key : Nat
  deriving DecidableEq

structure RevisionPair where
  staged : Nat
  durable : Nat
  deriving DecidableEq

abbrev Bindings := Identity → Option RevisionPair

def rebound (bindings : Bindings) (record : Identity) (expected : Option Nat) : Option Nat :=
  match bindings record with
  | none => expected
  | some pair => if expected = some pair.staged then some pair.durable else expected

def noteChange (bindings : Bindings) (record : Identity) (staged assigned returned : Nat) :
    Bindings :=
  if assigned = returned then
    fun target => if target = record then some ⟨staged, returned⟩ else bindings target
  else bindings

theorem latest_effective_write_rebinds_its_own_guard (before : Bindings)
    (record : Identity) (provisional durable : Nat) :
    rebound (noteChange before record provisional durable durable) record (some provisional) =
      some durable := by
  simp [noteChange, rebound]

theorem different_record_keeps_its_binding (before : Bindings)
    (record other : Identity) (staged assigned returned : Nat) (different : other ≠ record) :
    noteChange before record staged assigned returned other = before other := by
  by_cases changed : assigned = returned <;> simp [noteChange, changed, different]

theorem same_key_in_another_model_is_untouched (before : Bindings)
    (model other key staged durable : Nat) (different : other ≠ model) (expected : Option Nat) :
    rebound (noteChange before ⟨model, key⟩ staged durable durable) ⟨other, key⟩ expected =
      rebound before ⟨other, key⟩ expected := by
  have separate : (⟨other, key⟩ : Identity) ≠ ⟨model, key⟩ :=
    fun equal => different (congrArg Identity.model equal)
  simp only [rebound, different_record_keeps_its_binding _ _ _ _ _ _ separate]

theorem no_op_preserves_previous_guard (before : Bindings) (record : Identity)
    (staged assigned returned : Nat) (old : returned ≠ assigned) :
    noteChange before record staged assigned returned = before := by
  simp [noteChange, Ne.symm old]

theorem other_expected_revision_is_not_rewritten (before : Bindings) (record : Identity)
    (pair : RevisionPair) (bound : before record = some pair) (expected : Option Nat)
    (different : expected ≠ some pair.staged) :
    rebound before record expected = expected := by simp [rebound, bound, different]

structure ChangeResult where
  record : Identity
  staged : Nat
  assigned : Nat
  returned : Nat

def recordChanges (bindings : Bindings) (changes : List ChangeResult) : Bindings :=
  changes.foldl (fun current change =>
    noteChange current change.record change.staged change.assigned change.returned) bindings

theorem unrelated_changes_and_noops_keep_binding (bindings : Bindings)
    (target : Identity) (changes : List ChangeResult)
    (independent : ∀ change ∈ changes,
      target ≠ change.record ∨ change.returned ≠ change.assigned) :
    recordChanges bindings changes target = bindings target := by
  induction changes generalizing bindings with
  | nil => rfl
  | cons change rest ih =>
    change recordChanges (noteChange bindings change.record change.staged change.assigned change.returned)
      rest target = bindings target
    rw [ih _ (fun item inside => independent item (List.mem_cons_of_mem _ inside))]
    rcases independent change (by simp) with unrelated | noOp
    · exact different_record_keeps_its_binding _ _ _ _ _ _ unrelated
    · rw [no_op_preserves_previous_guard _ _ _ _ _ noOp]

theorem interleaved_changes_preserve_the_latest_effective_guard (bindings : Bindings)
    (target : Identity) (staged durable : Nat) (changes : List ChangeResult)
    (independent : ∀ change ∈ changes,
      target ≠ change.record ∨ change.returned ≠ change.assigned) :
    rebound (recordChanges (noteChange bindings target staged durable durable) changes)
      target (some staged) = some durable := by
  unfold rebound
  rw [unrelated_changes_and_noops_keep_binding _ _ _ independent]
  simp [noteChange]

end Maryk.TransactionGuardRebinding
