import Std

namespace Maryk.IndexedDbLeaseHandoff

/-- Until a waiting caller takes ownership, cancellation and confirmation of a
durably acquired lease can reach the adapter in either order. A previously
queued native read success can arrive even after abort returned. -/
inductive Notice where
  | cancel | acquired | readReady
  deriving DecidableEq

structure Waiter where
  cancelled : Bool := false
  acquired : Bool := false
  cleanupRequested : Bool := false
  cleanups : Nat := 0
  puts : Nat := 0

def observe (s : Waiter) (notice : Notice) : Waiter :=
  let updated := match notice with
    | .cancel => {s with cancelled := true}
    | .acquired => {s with acquired := true}
    | .readReady =>
      if s.cancelled || s.acquired then s else {s with puts := s.puts + 1}
  if updated.cancelled && updated.acquired && !updated.cleanupRequested then
    {updated with cleanupRequested := true, cleanups := updated.cleanups + 1}
  else updated

/-- Newest notice first. The independent specification only inspects which
facts occurred; it does not depend on their event order or delivery count. -/
def replay : List Notice → Waiter
  | [] => {}
  | event :: prior => observe (replay prior) event

private theorem replay_facts (events : List Notice) :
    let s := replay events
    s.cancelled = events.contains .cancel ∧ s.acquired = events.contains .acquired ∧
      s.cleanupRequested = (s.cancelled && s.acquired) ∧
      s.cleanups = (if s.cleanupRequested then 1 else 0) := by
  induction events with
  | nil => decide
  | cons event prior ih =>
    obtain ⟨cancelled, acquired, requested, count⟩ := ih
    dsimp only at cancelled acquired requested count ⊢
    cases c : (replay prior).cancelled <;> cases a : (replay prior).acquired <;> cases event <;>
      simp_all [replay, observe]

theorem cancellation_and_commit_request_cleanup_exactly_once (events : List Notice) :
    (replay events).cleanups =
      (if events.contains .cancel && events.contains .acquired then 1 else 0) := by
  obtain ⟨c, a, requested, count⟩ := replay_facts events
  simp only [count, requested, c, a]

theorem queued_read_after_cancel_cannot_write (events : List Notice)
    (cancelled : events.contains .cancel = true) :
    (replay (.readReady :: events)).puts = (replay events).puts := by
  have c := (replay_facts events).1.trans cancelled
  simp [replay, observe, c]
  split <;> rfl

inductive ReleaseResult
  | committed
  | aborted
  | acknowledgementLost

def releaseOwned (owner : Nat) (slot : Option Nat) : Option Nat :=
  if slot = some owner then none else slot

def nativeRelease (owner : Nat) (slot : Option Nat) : ReleaseResult → Option Nat
  | .committed | .acknowledgementLost => releaseOwned owner slot
  | .aborted => slot

/-- An unconfirmed release is retried once, reading ownership again in the
    second native transaction. Any operation result is fixed before cleanup. -/
def cleanup {Reply : Type} (reply : Reply) (owner : Nat) (slot : Option Nat)
    (first retry : ReleaseResult) (between : Option Nat → Option Nat) : Reply × Option Nat × Nat :=
  match first with
  | .committed => (reply, releaseOwned owner slot, 1)
  | .aborted | .acknowledgementLost => (reply, nativeRelease owner (between (nativeRelease owner slot first)) retry, 2)

theorem cleanup_preserves_reply_and_bounds_attempts {Reply : Type} (reply : Reply) (owner : Nat)
    (slot : Option Nat) (first retry : ReleaseResult) (between : Option Nat → Option Nat) :
    let result := cleanup reply owner slot first retry between
    result.1 = reply ∧ result.2.2 ≤ 2 := by
  cases first <;> simp [cleanup]

theorem confirmed_cleanup_uses_one_native_transaction {Reply : Type} (reply : Reply) (owner : Nat)
    (slot : Option Nat) (retry : ReleaseResult) (between : Option Nat → Option Nat) :
    (cleanup reply owner slot .committed retry between).2.2 = 1 := rfl

theorem cleanup_retry_keeps_new_owner {Reply : Type} (reply : Reply) (owner peer : Nat)
    (slot : Option Nat) (first retry : ReleaseResult) (between : Option Nat → Option Nat)
    (uncertain : first ≠ .committed)
    (takeover : between (nativeRelease owner slot first) = some peer) (newOwner : peer ≠ owner) :
    (cleanup reply owner slot first retry between).2.1 = some peer := by
  cases first
  case committed => exact False.elim (uncertain rfl)
  all_goals
    simp only [cleanup]
    rw [takeover]
    cases retry <;> simp [nativeRelease, releaseOwned, newOwner]

end Maryk.IndexedDbLeaseHandoff
