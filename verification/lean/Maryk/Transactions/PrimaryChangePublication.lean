import Std

namespace Maryk.PrimaryChangePublication

inductive Source where
  | ordinary | replay
  deriving DecidableEq

structure Event where
  revision : Nat
  valueChanged : Bool
  deriving DecidableEq

structure Record where
  value : Nat
  revision : Nat
  history : List Event
  notifications : List Event
  deriving DecidableEq

inductive Outcome where
  | rejected | accepted (revision : Nat)
  deriving DecidableEq

-- None represents a candidate the mutation processor classified as unchanged.
-- A compound candidate can contain effective edits even if their final value is equal.
-- Validation runs before either kind of candidate can publish.
def apply (current : Record) (source : Source) (version : Nat) (candidate : Option Nat)
    (valid : Bool) : Record × Outcome :=
  if !valid then (current, .rejected)
  else if version ≤ current.revision ∨ (source = .ordinary ∧ candidate = none) then
    (current, .accepted current.revision)
  else
    let event := ⟨version, candidate.isSome⟩
    (⟨candidate.getD current.value, version, current.history ++ [event],
      current.notifications ++ [event]⟩, .accepted version)

theorem rejected_candidate_publishes_nothing (current : Record) (source : Source)
    (version : Nat) (candidate : Option Nat) :
    apply current source version candidate false = (current, .rejected) := rfl

theorem ordinary_noop_preserves_revision_history_and_notifications
    (current : Record) (version : Nat) :
    apply current .ordinary version none true = (current, .accepted current.revision) := by
  simp [apply]

theorem successful_value_change_publishes_one_matching_event (current : Record)
    (source : Source) (version candidate : Nat) (fresh : current.revision < version) :
    apply current source version (some candidate) true =
      (⟨candidate, version, current.history ++ [⟨version, true⟩],
        current.notifications ++ [⟨version, true⟩]⟩, .accepted version) := by
  simp [apply, Nat.not_le_of_gt fresh]

theorem newer_replayed_noop_keeps_payload_and_records_its_revision
    (current : Record) (version : Nat) (fresh : current.revision < version) :
    apply current .replay version none true =
      (⟨current.value, version, current.history ++ [⟨version, false⟩],
        current.notifications ++ [⟨version, false⟩]⟩, .accepted version) := by
  simp [apply, Nat.not_le_of_gt fresh]

theorem replayed_noop_blocks_a_delayed_write
    (current : Record) (version delayed : Nat) (candidate : Option Nat)
    (fresh : current.revision < version) (older : delayed ≤ version) :
    let fenced := (apply current .replay version none true).1
    apply fenced .replay delayed candidate true = (fenced, .accepted version) := by
  rw [newer_replayed_noop_keeps_payload_and_records_its_revision current version fresh]
  simp [apply, older]

/-- Each bulk member has an allocated revision, but native commits can
    succeed independently of the order in which the actor flushes them. -/
def bulkRevision (base ordinal : Nat) : Nat := base + ordinal + 1

theorem bulk_reservation_fences_any_committed_member
    (base size ordinal later : Nat) (member : ordinal < size)
    (next : base + size < later) :
    bulkRevision base ordinal < later := by
  unfold bulkRevision
  omega

inductive BulkDelivery where
  | delivered (events : List Event)
  | gap

def finishBulkDelivery (committed emitted : List Event) (interrupted : Bool) : BulkDelivery :=
  if interrupted then .gap else .delivered (emitted ++ committed.drop emitted.length)

theorem bulk_delivery_matches_commits_after_any_ordered_prefix
    (committed : List Event) (flushed : Nat) :
    finishBulkDelivery committed (committed.take flushed) false = .delivered committed := by
  by_cases fits : flushed ≤ committed.length
  · simp [finishBulkDelivery, List.length_take, Nat.min_eq_left fits]
  · have full : committed.length ≤ flushed := by omega
    simp [finishBulkDelivery, List.take_of_length_le full]

theorem interrupted_bulk_delivery_reports_gap (committed emitted : List Event) :
    finishBulkDelivery committed emitted true = .gap := rfl

end Maryk.PrimaryChangePublication
