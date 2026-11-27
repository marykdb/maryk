import Std

namespace Maryk.CommitOrderedCursor

structure Stream where
  shard : Nat
  model : Nat
  deriving DecidableEq

structure Identity where
  stream : Stream
  commit : Nat
  revision : Nat
  key : Nat
  origin : Nat
  deriving DecidableEq

inductive EncodedPosition
  | prefix (stream : Stream) (commit : Nat)
  | record (identity : Identity)
  deriving DecidableEq

structure StoredCursor where
  active : Bool
  commitPosition : Option EncodedPosition
  deriving DecidableEq

inductive Cursor
  | waitingToActivate
  | commitOrdered (position : Option Identity)
  deriving DecidableEq

def validate (expected : Stream) (stored : StoredCursor) : Option Cursor :=
  match stored.active, stored.commitPosition with
  | false, none => some .waitingToActivate
  | true, none => some (.commitOrdered none)
  | true, some (.record identity) =>
    if identity.stream = expected then some (.commitOrdered (some identity)) else none
  | _, _ => none

theorem accepted_position_has_complete_same_stream_identity (expected : Stream)
    (stored : StoredCursor) (identity : Identity)
    (accepted : validate expected stored = some (.commitOrdered (some identity))) :
    stored.active = true ∧ stored.commitPosition = some (.record identity) ∧ identity.stream = expected := by
  cases stored with
  | mk active position =>
    cases active <;> cases position with
    | none => simp [validate] at accepted
    | some encoded =>
      cases encoded <;> simp_all [validate] <;>
        (rcases accepted with ⟨same, rfl⟩; exact same)

theorem boundary_prefix_is_not_a_consumed_entry (stream : Stream) (commit : Nat) :
    validate stream ⟨true, some (.prefix stream commit)⟩ = none := rfl

theorem commit_position_requires_active_phase (stream : Stream) (position : EncodedPosition) :
    validate stream ⟨false, some position⟩ = none := rfl

inductive TailResult (Event : Type)
  | gap
  | page (events : List Event)
  deriving DecidableEq

def readTail (stream : Stream) (stored : StoredCursor) (page : Cursor → List Event) : TailResult Event :=
  match validate stream stored with
  | none => .gap
  | some cursor => .page (page cursor)

theorem damaged_cursor_reports_gap_before_reading (stream : Stream) (stored : StoredCursor)
    (page : Cursor → List Event) (invalid : validate stream stored = none) :
    readTail stream stored page = .gap := by
  simp [readTail, invalid]

end Maryk.CommitOrderedCursor
