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

inductive ReadState where
  | pending
  | published (epoch : Nat)
  deriving DecidableEq

/-- The schema state and the referenced record bytes come from one native snapshot.
    The query planner supplies all model IDs it can follow before reading any rows. -/
def canReadAt (expected : Nat → Nat) (snapshot : Nat → ReadState) (models : List Nat) : Prop :=
  ∀ model ∈ models, snapshot model = .published (expected model)

theorem pending_reference_blocks_read (expected : Nat → Nat) (snapshot : Nat → ReadState)
    (owner target : Nat) (rest : List Nat) (pending : snapshot target = .pending) :
    ¬canReadAt expected snapshot (owner :: target :: rest) := by
  intro readable
  have published := readable target (by simp)
  rw [pending] at published
  contradiction

theorem unused_schema_cannot_affect_admission (expected : Nat → Nat)
    (left right : Nat → ReadState) (models : List Nat)
    (same : ∀ model ∈ models, left model = right model) :
    canReadAt expected left models ↔ canReadAt expected right models := by
  constructor
  · intro readable model used
    rw [← same model used]
    exact readable model used
  · intro readable model used
    rw [same model used]
    exact readable model used

/-- A target's earlier readiness can outlive neither a pending transition nor publication of
    incompatible data. Checking both models at separate snapshots can accept a read that
    cannot decode the target at the owner's snapshot. -/
example :
    let expected := fun _ : Nat => 1
    let earlier := fun _ : Nat => ReadState.published 1
    let later := fun model : Nat => if model = 0 then ReadState.published 1 else ReadState.published 2
    canReadAt expected earlier [1] ∧ canReadAt expected later [0] ∧
      ¬canReadAt expected later [0, 1] := by
  simp [canReadAt]

structure Decoder where
  modelName : Nat
  decode : Nat → Nat

/-- Even when native schema readiness is correct, matching by name alone
    cannot authorize the decoder carried by a reference predicate. -/
theorem model_name_does_not_determine_a_reference_match :
    ∃ registered requested : Decoder, ∃ cell wanted : Nat,
      registered.modelName = requested.modelName ∧
      requested.decode cell = wanted ∧ registered.decode cell ≠ wanted := by
  exact ⟨⟨1, id⟩, ⟨1, fun value => value + 1⟩, 1, 2, rfl, rfl, by decide⟩

theorem a_registered_binding_preserves_reference_matches (registered requested : Decoder)
    (binding : requested = registered) (cell wanted : Nat) :
    requested.decode cell = wanted ↔ registered.decode cell = wanted := by
  subst requested
  rfl

inductive BackgroundPhase where
  | waiting | handoff | migrating | ready
  deriving DecidableEq

def BackgroundPhase.order : BackgroundPhase → Nat
  | .waiting => 0 | .handoff => 1 | .migrating => 2 | .ready => 3

def BackgroundPhase.waits : BackgroundPhase → Bool
  | .waiting | .handoff => true | _ => false

def BackgroundPhase.pending : BackgroundPhase → Bool
  | .handoff | .migrating => true | _ => false

/-- The two atomic reads can observe different phases. During one opening a dependent
    enters the migrating set before leaving the waiting set. -/
theorem waiting_then_pending_covers_handoff (first second : BackgroundPhase)
    (forward : first.order ≤ second.order) (unfinished : second ≠ .ready) :
    (first.waits || second.pending) = true := by
  revert forward unfinished
  cases first <;> cases second <;> decide

example : (BackgroundPhase.waiting.pending || BackgroundPhase.migrating.waits) = false := rfl

end Maryk.MigrationPublication
