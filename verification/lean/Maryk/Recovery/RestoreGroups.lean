import Std

namespace Maryk.RestoreGroups

structure Event (Payload : Type) where
  version : Nat
  model : Nat
  payload : Payload

variable {Payload : Type}

def eventsAt (revision : Nat) (events : List (Event Payload)) : List (Event Payload) :=
  events.filter (fun event => event.version == revision)

/-- Input chunk and model boundaries do not create separate revision groups. -/
theorem complete_revision_across_chunks (revision : Nat) (first second : List (Event Payload)) :
    eventsAt revision (first ++ second) = eventsAt revision first ++ eventsAt revision second := by
  simp [eventsAt, List.filter_append]

theorem event_in_exact_revision_group (revision : Nat) (events : List (Event Payload)) (event : Event Payload) :
    event ∈ eventsAt revision events ↔ event ∈ events ∧ event.version = revision := by
  simp [eventsAt]

theorem source_event_has_a_group (events : List (Event Payload)) (event : Event Payload)
    (present : event ∈ events) :
    (event.version, eventsAt event.version events) ∈
      ((events.map Event.version).eraseDups.map (fun revision => (revision, eventsAt revision events))) := by
  apply List.mem_map.mpr
  exact ⟨event.version, List.mem_eraseDups.mpr (List.mem_map.mpr ⟨event, present, rfl⟩), rfl⟩

def visibleAt (cut : Nat) (committed : List (Event Payload)) : List (Event Payload) :=
  committed.filter (fun event => decide (event.version ≤ cut))

/-- Historical readers see all or none of a committed revision. -/
theorem snapshot_cannot_split_revision (events : List (Event Payload)) (revision cut : Nat) :
    visibleAt cut (eventsAt revision events) = if revision ≤ cut then eventsAt revision events else [] := by
  have same : ∀ event ∈ eventsAt revision events, event.version = revision :=
    fun event found => ((event_in_exact_revision_group revision events event).mp found).2
  unfold visibleAt
  by_cases within : revision ≤ cut
  · rw [ite_eq_left within]
    exact List.filter_eq_self.mpr fun event found => by simp [same event found, within]
  · rw [ite_eq_right within]
    apply List.filter_eq_nil_iff.mpr
    intro event found
    simp [same event found, within]

/-- The storage adapter installs one complete group or leaves the prior prefix. -/
def publishGroup (committed group : List (Event Payload)) (valid : Bool) : List (Event Payload) :=
  if valid then committed ++ group else committed

theorem failed_group_leaves_prior_prefix (committed group : List (Event Payload)) (cut : Nat) :
    visibleAt cut (publishGroup committed group false) = visibleAt cut committed := rfl

def replayUntilFailure (committed : List (Event Payload)) :
    List (Bool × List (Event Payload)) → List (Event Payload)
  | [] => committed
  | (false, _) :: _ => committed
  | (true, group) :: rest => replayUntilFailure (committed ++ group) rest

/-- Execution can leave a committed prefix but never a partial failed group
    or any of the groups that would have followed it. -/
theorem only_successful_prefix_survives (committed rejected : List (Event Payload))
    (successful : List (List (Event Payload))) (later : List (Bool × List (Event Payload))) :
    replayUntilFailure committed (successful.map (fun group => (true, group)) ++ (false, rejected) :: later) =
      committed ++ successful.flatten := by
  induction successful generalizing committed with
  | nil => simp [replayUntilFailure]
  | cons group rest ih =>
    simp [replayUntilFailure, ih, List.append_assoc]

theorem successful_group_is_visible_together (committed events : List (Event Payload))
    (revision cut : Nat) :
    visibleAt cut (publishGroup committed (eventsAt revision events) true) =
      visibleAt cut committed ++ (if revision ≤ cut then eventsAt revision events else []) := by
  simp only [publishGroup, ite_true, visibleAt, List.filter_append]
  exact congrArg (fun suffix => visibleAt cut committed ++ suffix) (snapshot_cannot_split_revision events revision cut)

def admittedRestore (fits : List (Event Payload) → Bool) (committed : List (Event Payload))
    (groups : List (List (Event Payload))) : List (Event Payload) :=
  if groups.all fits then committed ++ groups.flatten else committed

/-- Admission checks all groups before submitting the first one. -/
theorem late_over_budget_group_blocks_all_replay (fits : List (Event Payload) → Bool)
    (committed : List (Event Payload)) (before after : List (List (Event Payload))) (large : List (Event Payload))
    (tooLarge : fits large = false) :
    admittedRestore fits committed (before ++ large :: after) = committed := by
  simp [admittedRestore, tooLarge]

/-- The fast bound is sufficient only when it fits alongside the allocation bytes. -/
def replayGroupFits (budget allocations estimate exactSize : Nat) : Bool :=
  if allocations + estimate ≤ budget then true else decide (allocations + exactSize ≤ budget)

theorem replay_group_admission_matches_exact_size (budget allocations estimate exactSize : Nat)
    (upperBound : exactSize ≤ estimate) :
    replayGroupFits budget allocations estimate exactSize = decide (allocations + exactSize ≤ budget) := by
  unfold replayGroupFits
  split
  · rename_i fits
    simp [show allocations + exactSize ≤ budget by omega]
  · rfl

theorem increasing_replay_budget_preserves_admission (budget larger allocations estimate exactSize : Nat)
    (upperBound : exactSize ≤ estimate) (increases : budget ≤ larger)
    (fits : replayGroupFits budget allocations estimate exactSize = true) :
    replayGroupFits larger allocations estimate exactSize = true := by
  rw [replay_group_admission_matches_exact_size _ _ _ _ upperBound] at fits ⊢
  simp only [decide_eq_true_eq] at fits ⊢
  omega

-- A larger budget used to bypass exact sizing before the allocation charge was added.
private def oldReplayGroupFits (budget allocations estimate exactSize : Nat) : Bool :=
  let charged := if estimate ≤ budget then estimate else exactSize
  decide (allocations + charged ≤ budget)

example : oldReplayGroupFits 100 50 101 50 = true ∧
    oldReplayGroupFits 102 50 101 50 = false ∧ replayGroupFits 102 50 101 50 = true := by decide

-- A visible per-record prefix of one group could publish a row from one
-- model while omitting a row at the same logical revision in another model.
example :
    let first : Event Unit := ⟨7, 1, ()⟩
    let second : Event Unit := ⟨7, 2, ()⟩
    (visibleAt 7 [first]).length < (visibleAt 7 [first, second]).length := by decide

end Maryk.RestoreGroups
