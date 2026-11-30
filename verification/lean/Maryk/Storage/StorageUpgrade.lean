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

/-- The expansion count is sealed before deleting any source rows. -/
def stagingInventoryMatches (expected rows owners : Nat) : Prop :=
  rows = expected ∧ owners = rows

theorem paired_tail_loss_fails_validation (expected surviving : Nat) (lost : surviving < expected) :
    ¬ stagingInventoryMatches expected surviving surviving := by
  intro accepted
  exact Nat.ne_of_lt lost accepted.1

example : 0 = (0 : Nat) ∧ ¬ stagingInventoryMatches 1 0 0 := by simp [stagingInventoryMatches]

structure ExpansionPosition where
  tableId : Nat
  sequence : Nat
  key : List UInt8
  deriving DecidableEq

/-- The header and the full key are bound together when a cursor exceeds the inline limit. -/
def readExternalPosition (checksum : ExpansionPosition → Nat) (tableId sequence expected : Nat)
    (key : Option (List UInt8)) : Option ExpansionPosition := do
  let physicalKey ← key
  let position := ⟨tableId, sequence, physicalKey⟩
  if checksum position = expected then some position else none

theorem external_position_recovers_the_complete_cursor (checksum : ExpansionPosition → Nat)
    (position : ExpansionPosition) :
    readExternalPosition checksum position.tableId position.sequence (checksum position)
      (some position.key) = some position := by
  cases position
  simp [readExternalPosition]

theorem mismatched_external_position_cannot_advance (checksum : ExpansionPosition → Nat)
    (position : ExpansionPosition) (other : List UInt8)
    (different : checksum { position with key := other } ≠ checksum position) :
    readExternalPosition checksum position.tableId position.sequence (checksum position)
      (some other) = none := by
  simp [readExternalPosition, different]

def restoreNamespaceOrder (checkpoint discovered : List Nat) : Option (List Nat) :=
  if checkpoint.Nodup ∧ discovered.Nodup ∧ checkpoint.length = discovered.length ∧
      checkpoint.all (fun name => discovered.contains name) = true then some checkpoint else none

/-- A recovered ordinal keeps naming the same physical table after schema discovery reorders. -/
theorem recovered_ordinal_names_the_same_namespace (checkpoint discovered restored : List Nat)
    (accepted : restoreNamespaceOrder checkpoint discovered = some restored) (ordinal : Nat) :
    restored[ordinal]? = checkpoint[ordinal]? := by
  unfold restoreNamespaceOrder at accepted
  split at accepted <;> simp_all

example : restoreNamespaceOrder [2, 1, 3] [1, 2, 3] = some [2, 1, 3] ∧
    restoreNamespaceOrder [2, 1, 1] [1, 2, 3] = none := by decide

/-- Packed cells are validated as individual qualifiers before the outer row can be staged. -/
def convertPackedRows [DecidableEq Key] (convert : Key → Key)
    (rows : List (Key × Value)) : Option (List (Key × Value)) :=
  let converted := rows.map fun row => (convert row.1, row.2)
  if (converted.map Prod.fst).Nodup then some converted else none

theorem accepted_packed_rows_keep_all_values_at_distinct_qualifiers [DecidableEq Key]
    (convert : Key → Key) (rows result : List (Key × Value))
    (accepted : convertPackedRows convert rows = some result) :
    (result.map Prod.fst).Nodup ∧ result.map Prod.snd = rows.map Prod.snd := by
  dsimp only [convertPackedRows] at accepted
  split at accepted
  · simp only [Option.some.injEq] at accepted
    subst result
    exact ⟨by assumption, by simp [List.map_map, Function.comp_def]⟩
  · simp at accepted

-- Each converted cell was previously emitted, collapsing both original identities at lookup.
example : convertPackedRows (fun _ : Nat => 7) [(1, 12), (2, 34)] = none := by decide

def sourceSchemasCover (occupied schemas : List Nat) : Bool :=
  occupied.all (fun id => schemas.contains id)

/-- An omitted schema cannot be treated as an empty namespace in a published conversion. -/
theorem admitted_conversion_has_every_occupied_source_schema (occupied schemas : List Nat)
    (covered : sourceSchemasCover occupied schemas = true) (id : Nat) (hasRows : id ∈ occupied) :
    id ∈ schemas := by
  simpa [sourceSchemasCover, List.all_eq_true] using
    (List.all_eq_true.mp covered id hasRows)

example : sourceSchemasCover [1] [2] = false ∧ sourceSchemasCover [] [2] = true := by decide

/-- A model catalog includes both published definitions and durable initialization reservations. -/
abbrev ModelBinding := Nat × Nat

def consistentModelBindings (bindings : List ModelBinding) : Prop :=
  ∀ left ∈ bindings, ∀ right ∈ bindings, left.1 = right.1 ↔ left.2 = right.2

def reserveModelBinding (bindings : List ModelBinding) (binding : ModelBinding) :
    Option (List ModelBinding) :=
  if bindings.all (fun previous => decide (binding.1 = previous.1 ↔ binding.2 = previous.2))
  then some (binding :: bindings)
  else none

/-- Publishing or reserving a name keeps every existing source model under its existing ID. -/
theorem admitted_model_reservation_preserves_existing_bindings (bindings result : List ModelBinding)
    (binding : ModelBinding) (consistent : consistentModelBindings bindings)
    (accepted : reserveModelBinding bindings binding = some result) :
    consistentModelBindings result ∧ ∀ previous ∈ bindings, previous ∈ result := by
  unfold reserveModelBinding at accepted
  split at accepted
  next compatible =>
    simp only [Option.some.injEq] at accepted
    subst result
    have agrees (previous : ModelBinding) (member : previous ∈ bindings) :
        binding.1 = previous.1 ↔ binding.2 = previous.2 :=
      of_decide_eq_true (List.all_eq_true.mp compatible previous member)
    refine ⟨?_, fun previous member => List.mem_cons_of_mem binding member⟩
    intro left leftMember right rightMember
    rcases List.mem_cons.mp leftMember with leftHead | leftTail
    · subst left
      rcases List.mem_cons.mp rightMember with rightHead | rightTail
      · subst right
        simp
      · exact agrees right rightTail
    · rcases List.mem_cons.mp rightMember with rightHead | rightTail
      · subst right
        exact ⟨fun eq => ((agrees left leftTail).mp eq.symm).symm,
          fun eq => ((agrees left leftTail).mpr eq.symm).symm⟩
      · exact consistent left leftTail right rightTail
  · simp at accepted

-- A published-only catalogue permits the rebound. The durable reservation rules it out.
example : (reserveModelBinding [(1, 7)] (3, 8)).isSome = true ∧
    reserveModelBinding [(1, 7), (2, 8)] (3, 8) = none := by decide

end Maryk.StorageUpgrade
