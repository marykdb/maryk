import Std

namespace Maryk.StorageUpgrade

abbrev Table (Key Value : Type) := Key → Option Value

/-- A staged row holds the original identity and the complete converted image. -/
structure Entry (Key Value : Type) where
  source : Key
  target : Key
  value : Value

variable {Key Value State : Type}

def eraseSources [DecidableEq Key] (table : Table Key Value) (entries : List (Entry Key Value)) :
    Table Key Value :=
  fun key => if entries.any (fun entry => entry.source == key) then none else table key

def installTargets [DecidableEq Key] (table : Table Key Value) :
    List (Entry Key Value) → Table Key Value
  | [] => table
  | entry :: tail =>
      installTargets (fun key => if entry.target = key then some entry.value else table key) tail

theorem install_preserves_other_keys [DecidableEq Key] (table : Table Key Value)
    (entries : List (Entry Key Value)) (key : Key)
    (absent : ∀ entry ∈ entries, entry.target ≠ key) :
    installTargets table entries key = table key := by
  induction entries generalizing table with
  | nil => rfl
  | cons entry tail ih =>
      simp only [installTargets]
      rw [ih _ (fun row member => absent row (List.mem_cons_of_mem _ member))]
      simp [absent entry (by simp)]

theorem install_agrees_at_target [DecidableEq Key] (table : Table Key Value)
    (entries : List (Entry Key Value)) (key : Key) (value : Value)
    (agrees : ∀ entry ∈ entries, entry.target = key → entry.value = value)
    (present : ∃ entry ∈ entries, entry.target = key) :
    installTargets table entries key = some value := by
  induction entries generalizing table with
  | nil => simp at present
  | cons entry tail ih =>
      simp only [installTargets]
      by_cases later : ∃ row ∈ tail, row.target = key
      · exact ih _ (fun row member => agrees row (List.mem_cons_of_mem _ member)) later
      · rw [install_preserves_other_keys _ tail key (fun row member equal =>
          later ⟨row, member, equal⟩)]
        obtain ⟨row, member, equal⟩ := present
        rcases List.mem_cons.mp member with same | member
        · subst row
          simp [equal, agrees entry (by simp) equal]
        · exact False.elim (later ⟨row, member, equal⟩)

/-- The reference is the converted image at each target, plus untouched source
rows. Its lookup is independent of the order of removal and installation. -/
def reference (untouched converted : Table Key Value) : Table Key Value :=
  fun key => (converted key).or (untouched key)

theorem phased_rewrite_matches_reference [DecidableEq Key]
    (source untouched converted : Table Key Value) (entries : List (Entry Key Value))
    (untouched_at : ∀ key, untouched key =
      if entries.any (fun row => row.source == key) then none else source key)
    (stage_value : ∀ row ∈ entries, converted row.target = some row.value)
    (target_complete : ∀ key value, converted key = some value →
      ∃ row ∈ entries, row.target = key) :
    installTargets (eraseSources source entries) entries = reference untouched converted := by
  funext key
  cases image : converted key with
  | none =>
      rw [install_preserves_other_keys _ entries key (fun row member equal => by
        have found := stage_value row member
        rw [equal, image] at found
        contradiction)]
      simp [eraseSources, reference, image, untouched_at]
  | some value =>
      rw [install_agrees_at_target _ entries key value (fun row member equal => by
        have found := stage_value row member
        rw [equal, image] at found
        exact (Option.some.inj found).symm) (target_complete key value image)]
      simp [reference, image]

/-- Each transaction changes the durable image and its completed-batch cursor together. -/
structure Durable (State : Type) where
  image : State
  cursor : Nat
deriving DecidableEq

def applyBatch (state : Durable State) (batch : State → State) : Durable State :=
  ⟨batch state.image, state.cursor + 1⟩

def run (state : Durable State) (batches : List (State → State)) : Durable State :=
  batches.foldl applyBatch state

theorem run_cursor (state : Durable State) (batches : List (State → State)) :
    (run state batches).cursor = state.cursor + batches.length := by
  induction batches generalizing state with
  | nil => simp [run]
  | cons batch tail ih =>
      change (run (applyBatch state batch) tail).cursor = _
      rw [ih]
      simp [applyBatch]
      omega

/-- Crash recovery reads only the durable image and skips its committed prefix. -/
def resume (state : Durable State) (batches : List (State → State)) : Durable State :=
  run state (batches.drop state.cursor)

theorem resume_after_atomic_boundary (image : State)
    (committed pending : List (State → State)) :
    resume (run ⟨image, 0⟩ committed) (committed ++ pending) =
      run ⟨image, 0⟩ (committed ++ pending) := by
  unfold resume
  rw [run_cursor]
  simp [run, List.foldl_append]

/-- Both observations of an in-flight commit recover to the same result.
The batch need not be idempotent. -/
theorem crash_before_or_after_commit (image : State) (committed pending : List (State → State))
    (batch : State → State) (committedBeforeCrash : Bool) :
    let schedule := committed ++ batch :: pending
    let durable := if committedBeforeCrash then run ⟨image, 0⟩ (committed ++ [batch])
      else run ⟨image, 0⟩ committed
    resume durable schedule = run ⟨image, 0⟩ schedule := by
  cases committedBeforeCrash
  · exact resume_after_atomic_boundary image committed (batch :: pending)
  · simpa [List.append_assoc] using resume_after_atomic_boundary image (committed ++ [batch]) pending

/-- Conversion and cleanup cannot publish the new format. Only the final
transaction changes the format stamp and removes the checkpoint. -/
structure Opening (State : Type) where
  image : State
  current : Bool
  checkpoint : Bool

def upgradeBatch (batch : State → State) (state : Opening State) : Opening State :=
  ⟨batch state.image, state.current, true⟩

def publish (state : Opening State) : Opening State :=
  ⟨state.image, true, false⟩

theorem work_prefix_is_not_current (state : Durable (Opening State))
    (work : List (State → State)) (legacy : state.image.current = false) :
    (run state (work.map upgradeBatch)).image.current = false := by
  induction work generalizing state with
  | nil => exact legacy
  | cons batch tail ih =>
      exact ih (applyBatch state (upgradeBatch batch)) legacy

theorem publish_after_restart (image : State) (workDone workPending : List (State → State)) :
    let initial : Durable (Opening State) := ⟨⟨image, false, false⟩, 0⟩
    let done := workDone.map upgradeBatch
    let pending := workPending.map upgradeBatch
    let recovered := resume (run initial done) (done ++ pending ++ [publish])
    recovered.image = ⟨(workDone ++ workPending).foldl (fun old batch => batch old) image,
      true, false⟩ := by
  have replay (state : Durable (Opening State)) (work : List (State → State)) :
      (run state (work.map upgradeBatch)).image.image =
        work.foldl (fun old batch => batch old) state.image.image := by
    induction work generalizing state with
    | nil => rfl
    | cons batch tail ih => exact ih (applyBatch state (upgradeBatch batch))
  dsimp
  rw [List.append_assoc, resume_after_atomic_boundary, ← List.append_assoc, ← List.map_append]
  simp only [run, List.foldl_append, List.foldl_cons, List.foldl_nil, applyBatch, publish]
  simpa only [run, List.foldl_append] using
    congrArg (fun data => (⟨data, true, false⟩ : Opening State))
      (replay ⟨⟨image, false, false⟩, 0⟩ (workDone ++ workPending))

private def source : Table Nat Nat
  | 0 => some 12
  | 1 => some 34
  | _ => none

private def swap : List (Entry Nat Nat) := [⟨0, 1, 12⟩, ⟨1, 0, 34⟩]

-- Erase/install per row destroys a previously installed image during a swap.
example : (swap.foldl (fun table row => installTargets (eraseSources table [row]) [row])
    source) 1 = none := by decide

example : (installTargets (eraseSources source swap) swap) 0 = some 34 ∧
    (installTargets (eraseSources source swap) swap) 1 = some 12 := by decide

-- Writing a cursor separately could skip or repeat a non-idempotent change.
example : (resume ⟨10, 1⟩ [(fun n : Nat => n + 1)]).image = 10 ∧
    (resume ⟨11, 0⟩ [(fun n : Nat => n + 1)]).image = 12 ∧
    (run ⟨10, 0⟩ [(fun n : Nat => n + 1)]).image = 11 := by decide

end Maryk.StorageUpgrade
