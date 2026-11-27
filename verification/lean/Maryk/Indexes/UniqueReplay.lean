import Maryk.Replay.OrderedCatchUp

namespace Maryk.UniqueReplay

open OrderedCatchUp

set_option autoImplicit false

/-- A key is ready once every owner of a claim it needs has left the pending batch. -/
def ready (owners : Key → List Key) (pending : List Key) (key : Key) : Bool :=
  (owners key).all fun owner => !(pending.contains owner)

def chooseReady (owners : Key → List Key) (pending : List Key) : Option Key :=
  pending.find? (ready owners pending)

def schedule (owners : Key → List Key) : Nat → List Key → Option (List Key)
  | _, [] => some []
  | 0, _ :: _ => none
  | fuel + 1, first :: rest =>
    (chooseReady owners (first :: rest)).bind fun key =>
      (schedule owners fuel ((first :: rest).erase key)).map (key :: ·)

def legal (owners : Key → List Key) (pending : List Key) : List Key → Prop
  | [] => True
  | key :: tail => key ∈ pending ∧ ready owners pending key ∧
    legal owners (pending.erase key) tail

theorem acyclic_pending_has_ready_key (rank : Key → Nat) (owners : Key → List Key)
    (pending : List Key) (nonempty : pending ≠ [])
    (earlier : ∀ key ∈ pending, ∀ owner ∈ owners key, rank owner < rank key) :
    ∃ key ∈ pending, ready owners pending key = true := by
  let least := pending.minOn rank nonempty
  have present : least ∈ pending := List.minOn_mem
  refine ⟨least, present, List.all_eq_true.mpr ?_⟩
  intro owner required
  by_cases blocks : owner ∈ pending
  · have minimal : rank least ≤ rank owner := List.apply_minOn_le_of_mem blocks
    have earlierOwner := earlier least present owner required
    omega
  · simp [blocks]

theorem ranked_wait_queue_cannot_stall (rank : Key → Nat) (owners : Key → List Key)
    (pending : List Key)
    (earlier : ∀ key ∈ pending, ∀ owner ∈ owners key, rank owner < rank key)
    (allWaiting : ∀ key ∈ pending, ∃ owner ∈ owners key, owner ∈ pending) :
    pending = [] := by
  by_cases empty : pending = []
  · exact empty
  · exfalso
    obtain ⟨key, present, isReady⟩ := acyclic_pending_has_ready_key rank owners pending empty earlier
    obtain ⟨owner, required, blocks⟩ := allWaiting key present
    have readyOwner := List.all_eq_true.mp isReady owner required
    simp [blocks] at readyOwner

theorem ranked_batch_has_complete_schedule (rank : Key → Nat) (owners : Key → List Key)
    (fuel : Nat) (pending : List Key) (enough : pending.length ≤ fuel)
    (earlier : ∀ key ∈ pending, ∀ owner ∈ owners key, rank owner < rank key) :
    ∃ emitted, schedule owners fuel pending = some emitted := by
  induction fuel generalizing pending with
  | zero =>
    cases pending with
    | nil => exact ⟨[], rfl⟩
    | cons first rest => simp at enough
  | succ fuel ih =>
    cases pending with
    | nil => exact ⟨[], rfl⟩
    | cons first rest =>
      let pending := first :: rest
      obtain ⟨candidate, present, isReady⟩ :=
        acyclic_pending_has_ready_key rank owners pending (by simp [pending]) earlier
      cases chosen : chooseReady owners pending with
      | none =>
        have absent := List.find?_eq_none.mp chosen candidate present
        exact False.elim (absent isReady)
      | some key =>
        have inBatch : key ∈ pending := List.mem_of_find?_eq_some chosen
        have fewer : (pending.erase key).length ≤ fuel := by
          have pendingBound : pending.length ≤ fuel + 1 := enough
          rw [List.length_erase_of_mem inBatch]
          omega
        obtain ⟨tail, emitted⟩ := ih (pending.erase key) fewer
          (fun item included => earlier item (List.erase_subset included))
        simp only [pending] at chosen emitted
        exact ⟨key :: tail, by simp [schedule, chosen, emitted]⟩

theorem schedule_preserves_events_and_ordering_constraints (owners : Key → List Key)
    (fuel : Nat) (pending emitted : List Key) (result : schedule owners fuel pending = some emitted) :
    emitted.Perm pending ∧ legal owners pending emitted := by
  induction fuel generalizing pending emitted with
  | zero =>
    cases pending <;> simp_all [schedule, legal]
  | succ fuel ih =>
    cases pending with
    | nil => simp_all [schedule]
    | cons first rest =>
      let pending := first :: rest
      cases chosen : chooseReady owners pending with
      | none =>
        simp only [pending] at chosen
        simp [schedule, chosen] at result
      | some key =>
        have inBatch : key ∈ pending := List.mem_of_find?_eq_some chosen
        have eligible : ready owners pending key := List.find?_some chosen
        cases scheduled : schedule owners fuel (pending.erase key) with
        | none =>
          simp only [pending] at chosen scheduled
          simp [schedule, chosen, scheduled] at result
        | some tail =>
          have emittedKeys : key :: tail = emitted := by
            simp only [pending] at chosen scheduled
            simpa [schedule, chosen, scheduled] using result
          rw [← emittedKeys]
          obtain ⟨permutation, readyTail⟩ := ih (pending.erase key) tail scheduled
          exact ⟨(permutation.cons key).trans (List.perm_cons_erase inBatch).symm,
            ⟨inBatch, eligible, readyTail⟩⟩

theorem every_scheduled_prefix_is_ready (owners : Key → List Key)
    (fuel : Nat) (pending emitted : List Key) (length : Nat)
    (result : schedule owners fuel pending = some emitted) :
    legal owners pending (emitted.take length) := by
  have complete := (schedule_preserves_events_and_ordering_constraints owners fuel pending emitted result).2
  clear result
  induction emitted generalizing pending length with
  | nil => simp [legal]
  | cons key rest ih =>
    cases length with
    | zero => simp [legal]
    | succ length =>
      exact ⟨complete.1, complete.2.1, ih (pending.erase key) length complete.2.2⟩

/-- An engine must fence the committed version before applying a delta.
    This applies even when the delta is not idempotent, such as a list append. -/
def applyVersioned {Payload : Type} (row : Row Payload) (version : Revision)
    (delta : Payload → Payload) : Row Payload :=
  if row.revision < version then { row with revision := version, payload := delta row.payload } else row

theorem committed_version_retry_is_idempotent {Payload : Type}
    (row : Row Payload) (version : Revision) (delta : Payload → Payload) :
    applyVersioned (applyVersioned row version delta) version delta = applyVersioned row version delta := by
  by_cases newer : row.revision < version <;> simp [applyVersioned, newer]

theorem increasing_record_versions_are_distinct (versions : List Revision)
    (increasing : versions.Pairwise (· < ·)) : versions.Nodup :=
  increasing.imp Nat.ne_of_lt

private def chain (key : Key) : List Key :=
  if key = 1 then [2] else if key = 2 then [3] else []

example : ready chain [1, 2, 3] 1 = false := by decide
example : schedule chain 3 [1, 2, 3] = some [3, 2, 1] := by decide
example : schedule (fun key => if key = 1 then [2] else [1]) 2 [1, 2] = none := by decide
example :
    let original : Row (List Nat) := ⟨1, 1, 4, [10]⟩
    let append := fun items : List Nat => items ++ [20]
    (applyVersioned (applyVersioned original 5 append) 5 append).payload = [10, 20] := by
  decide

end Maryk.UniqueReplay
