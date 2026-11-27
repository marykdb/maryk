import Std

namespace Maryk.ReplicationPrefix

structure Row (Payload : Type) where
  revision : Nat
  payload : Payload

structure Event (Payload : Type) where
  key : Nat
  revision : Nat
  change : Payload → Payload

abbrev Store (Payload : Type) := Nat → Row Payload

def apply (s : Store P) (event : Event P) : Store P :=
  fun key =>
    if key = event.key ∧ (s key).revision < event.revision then
      ⟨event.revision, event.change (s key).payload⟩
    else s key

def replay (s : Store P) (events : List (Event P)) : Store P :=
  events.foldl apply s

theorem revision_does_not_decrease (s : Store P) (event : Event P) (key : Nat) :
    (s key).revision ≤ (apply s event key).revision := by
  unfold apply
  split
  · rename_i h
    exact Nat.le_of_lt h.2
  · exact Nat.le_refl _

theorem replay_revisions_do_not_decrease (s : Store P) (events : List (Event P)) (key : Nat) :
    (s key).revision ≤ (replay s events key).revision := by
  induction events generalizing s with
  | nil => exact Nat.le_refl _
  | cons event tail ih =>
    exact Nat.le_trans (revision_does_not_decrease s event key) (ih (apply s event))

theorem replay_covers_each_event_revision (s : Store P) (events : List (Event P))
    (event : Event P) (inBatch : event ∈ events) :
    event.revision ≤ (replay s events event.key).revision := by
  induction events generalizing s with
  | nil => simp at inBatch
  | cons head tail ih =>
    rcases List.mem_cons.mp inBatch with same | later
    · subst head
      apply Nat.le_trans _ (replay_revisions_do_not_decrease (apply s event) tail event.key)
      by_cases newer : (s event.key).revision < event.revision
      · simp [apply, newer]
      · simpa [apply, newer] using Nat.le_of_not_gt newer
    · exact ih (apply s head) later

theorem replay_skips_covered_events (s : Store P) (events : List (Event P))
    (covered : ∀ event ∈ events, event.revision ≤ (s event.key).revision) :
    replay s events = s := by
  induction events with
  | nil => rfl
  | cons event tail ih =>
    have same : apply s event = s := by
      funext key
      by_cases atKey : key = event.key
      · subst key
        simp [apply, Nat.not_lt_of_ge (covered event (by simp))]
      · simp [apply, atKey]
    change replay (apply s event) tail = s
    rw [same]
    exact ih (fun item inside => covered item (List.mem_cons_of_mem _ inside))

/-- A crash leaves a durable prefix of the schedule. Retry can include that entire prefix.
    As a consequence, any view derived from the resulting rows agrees as well. -/
theorem retry_after_any_committed_prefix (s : Store P) (events : List (Event P)) (n : Nat) :
    replay (replay s (events.take n)) events = replay s events := by
  let prefixEvents := events.take n
  let suffixEvents := events.drop n
  have split : prefixEvents ++ suffixEvents = events := List.take_append_drop n events
  have alreadyApplied : replay (replay s prefixEvents) prefixEvents = replay s prefixEvents :=
    replay_skips_covered_events _ _ fun event inside =>
      replay_covers_each_event_revision s prefixEvents event inside
  change replay (replay s prefixEvents) events = replay s events
  rw [← split]
  simp only [replay, List.foldl_append] at ⊢
  exact congrArg (fun store => suffixEvents.foldl apply store) alreadyApplied

/-- Dependency order can shift between different records after a retry. For already
    admissible writes, changing that order cannot change the primary row images. -/
theorem independent_record_events_commute (s : Store P) (a b : Event P)
    (different : a.key ≠ b.key) :
    apply (apply s a) b = apply (apply s b) a := by
  funext key
  by_cases atA : key = a.key
  · subst key
    simp [apply, different]
  · by_cases atB : key = b.key
    · subst key
      simp [apply, atA]
    · simp [apply, atA, atB]

end Maryk.ReplicationPrefix
