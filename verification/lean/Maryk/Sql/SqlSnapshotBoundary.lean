namespace Maryk.SqlSnapshotBoundary

inductive HistoricalRead where
  | latest
  | atRevision (revision : Nat)
  deriving DecidableEq

inductive ReadOpening where
  | current
  | historical (read : HistoricalRead)
  deriving DecidableEq

inductive ReadAction where
  | readCurrent
  | reserveWatermark (read : HistoricalRead)
  | reject
  deriving DecidableEq

def planOpening (keepsHistory authoritative : Bool) : ReadOpening → ReadAction
  | .current => .readCurrent
  | .historical request =>
      if keepsHistory && authoritative then .reserveWatermark request else .reject

def atWatermark (exclusive : Nat) : HistoricalRead → Option Nat
  | .latest => if exclusive = 0 then none else some (exclusive - 1)
  | .atRevision revision => if revision < exclusive then some revision else none

theorem current_does_not_reserve_watermark (keepsHistory authoritative : Bool) :
    planOpening keepsHistory authoritative .current = .readCurrent := rfl

theorem reservation_requires_retention_and_authority (keepsHistory authoritative : Bool)
    (request : HistoricalRead)
    (reserved : planOpening keepsHistory authoritative (.historical request) =
      .reserveWatermark request) :
    keepsHistory = true ∧ authoritative = true := by
  cases keepsHistory <;> cases authoritative <;> simp_all [planOpening]

theorem admitted_historical_read_precedes_exclusive_watermark (exclusive revision : Nat)
    (request : HistoricalRead) (accepted : atWatermark exclusive request = some revision) :
    revision < exclusive := by
  cases request with
  | latest =>
    cases exclusive <;> simp_all [atWatermark]
  | atRevision requested =>
    by_cases inside : requested < exclusive
    · simp [atWatermark, inside] at accepted
      exact accepted ▸ inside
    · simp [atWatermark, inside] at accepted

-- The proxy has retained history and the provider interface. Its backend lacks authority.
example : planOpening true false (.historical .latest) = .reject := by decide

example : atWatermark 42 (.atRevision 42) = none ∧ atWatermark 42 .latest = some 41 := by decide

end Maryk.SqlSnapshotBoundary
