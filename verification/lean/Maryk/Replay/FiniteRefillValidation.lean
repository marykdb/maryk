import Maryk.Replay.OrderedCatchUp

namespace Maryk.FiniteRefillValidation

open Maryk.OrderedCatchUp

set_option autoImplicit false

/-- After the ordered header has been read, only hard deletions contribute
    evidence to the finite ordered-view branch of processUpdateResponse. -/
inductive Event
  | hardDelete (key : Key) (version : Revision)
  | other
  deriving DecidableEq

def hardDeletes (events : List Event) : List (Key × Revision) :=
  events.filterMap fun
    | .hardDelete key version => some (key, version)
    | .other => none

def deletionSlotCount (keys : List Key) (deletes : List (Key × Revision)) : Nat :=
  (((deletes.map Prod.fst).filter (· ∉ keys)).eraseDups).length

private def versionsFor (key : Key) (deletes : List (Key × Revision)) : List Revision :=
  (deletes.filter (fun deletion => deletion.1 == key)).map Prod.snd

private def laterLifetime (key : Key) (created : Revision) (deletes : List (Key × Revision)) : Bool :=
  match (versionsFor key deletes).max? with
  | none => true
  | some latest => decide (latest < created)

/-- A maximum per key, as computed by Kotlin, enforces the lifetime check
    against every observed hard deletion, independent of their order. -/
theorem latest_deletion_checks_every_lifetime (key : Key) (created : Revision)
    (deletes : List (Key × Revision)) :
    laterLifetime key created deletes = true ↔
      ∀ deletion ∈ deletes, deletion.1 = key → deletion.2 < created := by
  have versions : ∀ v, v ∈ versionsFor key deletes ↔ (key, v) ∈ deletes := by
    intro v
    simp [versionsFor, List.mem_map, List.mem_filter, Prod.exists]
  have allVersions : (∀ v ∈ versionsFor key deletes, v < created) ↔
      ∀ deletion ∈ deletes, deletion.1 = key → deletion.2 < created := by
    constructor
    · intro earlier ⟨k, v⟩ member equal
      change k = key at equal
      subst k
      exact earlier v ((versions v).mpr member)
    · intro earlier v member
      exact earlier (key, v) ((versions v).mp member) rfl
  rw [← allVersions]
  unfold laterLifetime
  cases maximum : (versionsFor key deletes).max? with
  | none => simp [List.max?_eq_none_iff.mp maximum]
  | some latest =>
      obtain ⟨member, upper⟩ := List.max?_eq_some_iff.mp maximum
      simpa using show latest < created ↔ ∀ v ∈ versionsFor key deletes, v < created from
        ⟨fun h v hv => Nat.lt_of_le_of_lt (upper v hv) h, fun h => h latest member⟩

/-- The header may repeat keys in a point response. Uniqueness and
    disjointness apply only to the refill suffix. -/
def admit {Payload : Type} (keys : List Key) (checkpoint viewCheckpoint : Revision)
    (view : List (Row Payload)) (events : List Event) : Option (List (Row Payload)) :=
  let extra := view.drop keys.length
  let deletes := hardDeletes events
  if (extra.map Row.key).Nodup ∧
      extra.all (fun row => row.key ∉ keys && laterLifetime row.key row.lifetime deletes) then
    acceptFiniteView keys checkpoint viewCheckpoint view (deletionSlotCount keys deletes)
  else none

theorem admission_iff {Payload : Type} (keys : List Key) (checkpoint viewCheckpoint : Revision)
    (view : List (Row Payload)) (events : List Event) :
    admit keys checkpoint viewCheckpoint view events = some view ↔
      checkpoint = viewCheckpoint ∧ keys = (view.map Row.key).take keys.length ∧
      view.length - keys.length ≤ deletionSlotCount keys (hardDeletes events) ∧
      ((view.drop keys.length).map Row.key).Nodup ∧
      ∀ row ∈ view.drop keys.length,
        refillIdentityAllowed keys (hardDeletes events) row.key row.lifetime := by
  simp [admit, acceptFiniteView, List.all_eq_true, latest_deletion_checks_every_lifetime,
    refillIdentityAllowed, and_assoc, and_left_comm, and_comm]

private def row (key created : Nat) : Row Unit := ⟨key, created, created, ()⟩

-- A repeated position in the header is valid. Repeating it in a refill is invalid.
example : admit [1, 1] 9 9 [row 1 0, row 1 0] [] = some [row 1 0, row 1 0] := by decide
example : admit [1] 9 9 [row 1 0, row 1 0] [.hardDelete 2 3] = none := by decide
-- Two deletions of one key occupy one slot. A delivered key consumes none.
example : admit [] 9 9 [row 1 5, row 2 5] [.hardDelete 3 1, .hardDelete 3 2] = none := by decide
example : admit [1] 9 9 [row 1 5, row 2 5] [.hardDelete 1 1, .other] = none := by decide
-- Distinct slots do not admit duplicate refill keys.
example : admit [] 9 9 [row 1 5, row 1 5] [.hardDelete 2 1, .hardDelete 3 1] = none := by decide
-- The maximum deletion disqualifies its own lifetime. A later creation survives.
example : admit [] 9 9 [row 1 5] [.hardDelete 1 5, .hardDelete 1 2] = none := by decide
example : admit [] 9 9 [row 1 6] [.hardDelete 1 5, .hardDelete 1 2] = some [row 1 6] := by decide

end Maryk.FiniteRefillValidation
