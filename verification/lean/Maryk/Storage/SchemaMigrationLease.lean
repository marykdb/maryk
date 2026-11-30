import Std

namespace Maryk.SchemaMigrationLease

structure Lease where
  owner : Nat
  migration : Nat
  expires : Nat
  fence : Nat
  deriving DecidableEq

inductive Read where
  | missing
  | invalid
  | decoded (lease : Lease)
  deriving DecidableEq

inductive Outcome where
  | acquire (lease : Lease)
  | busy
  | damaged
  | exhausted
  deriving DecidableEq

abbrev maxFence : Nat := 2 ^ 64 - 1

-- A failed decode of a present row is never evidence for a fresh allocation.
def acquire (slot : Read) (owner migration now deadline : Nat) : Outcome :=
  match slot with
  | .missing => .acquire ⟨owner, migration, deadline, 1⟩
  | .invalid => .damaged
  | .decoded current =>
    if now < current.expires ∧ current.owner ≠ owner then .busy
    else if current.fence < maxFence then
      .acquire ⟨owner, migration, deadline, current.fence + 1⟩
    else .exhausted

theorem damaged_row_never_allocates (owner migration now deadline : Nat) :
    acquire .invalid owner migration now deadline = .damaged := rfl

theorem acquisition_increases_fence_without_wrapping (prior next : Lease)
    (owner migration now deadline : Nat)
    (acquired : acquire (.decoded prior) owner migration now deadline = .acquire next) :
    prior.fence < next.fence ∧ next.fence ≤ maxFence := by
  simp only [acquire] at acquired
  split at acquired
  · contradiction
  · split at acquired
    · cases acquired
      change prior.fence < prior.fence + 1 ∧ prior.fence + 1 ≤ maxFence
      omega
    · contradiction

theorem live_peer_prevents_takeover (prior : Lease) (owner migration now deadline : Nat)
    (live : now < prior.expires) (peer : prior.owner ≠ owner) :
    acquire (.decoded prior) owner migration now deadline = .busy := by
  simp [acquire, live, peer]

def owns (expected actual : Lease) : Prop :=
  expected.owner = actual.owner ∧ expected.migration = actual.migration ∧
    expected.fence = actual.fence

def mayWrite (expected actual : Lease) (now : Nat) : Prop :=
  owns expected actual ∧ now < actual.expires

def release (expected actual : Lease) : Lease :=
  if expected.owner = actual.owner ∧ expected.migration = actual.migration ∧ expected.fence = actual.fence
  then { actual with expires := 0 } else actual

theorem superseded_worker_cannot_write_or_expire_replacement (prior next : Lease)
    (owner migration now deadline : Nat)
    (acquired : acquire (.decoded prior) owner migration now deadline = .acquire next) :
    ¬ mayWrite prior next now ∧ release prior next = next := by
  have changed := Nat.ne_of_lt (acquisition_increases_fence_without_wrapping
    prior next owner migration now deadline acquired).1
  simp [mayWrite, owns, release, changed]

theorem release_keeps_fence (expected actual : Lease) :
    (release expected actual).fence = actual.fence := by
  unfold release
  split <;> rfl

-- Collapsing a decode failure to absence used to issue fence 1 even if the
-- stored bytes carried a higher fence in another field.
def oldRead : Read → Read
  | .invalid => .missing
  | result => result

example : acquire (oldRead .invalid) 10 11 20 30 = .acquire ⟨10, 11, 30, 1⟩ := by decide
example : acquire .invalid 10 11 20 30 = .damaged := by decide
example : acquire (.decoded ⟨1, 2, 0, maxFence⟩) 1 2 20 30 = .exhausted := by decide

def renew (expected actual : Lease) (attemptTime deadline : Nat) : Lease :=
  if expected.owner = actual.owner ∧ expected.migration = actual.migration ∧
    expected.fence = actual.fence ∧ attemptTime < actual.expires
  then { actual with expires := deadline } else actual

theorem retried_heartbeat_cannot_revive_expired_lease (expected actual : Lease)
    (retryTime deadline : Nat) (expired : actual.expires ≤ retryTime) :
    renew expected actual retryTime deadline = actual := by
  simp [renew, Nat.not_lt_of_ge expired]

theorem old_heartbeat_cannot_renew_replacement (expected actual : Lease)
    (retryTime deadline : Nat) (newFence : expected.fence ≠ actual.fence) :
    renew expected actual retryTime deadline = actual := by
  simp [renew, newFence]

private def sample : Lease := ⟨1, 1, 110, 1⟩
example : (renew sample sample 50 150).expires = 150 := by decide
example : (renew sample sample 110 210).expires = 110 := by decide

/-- A guarded native write can renew its still-live lease as part of the same transaction. -/
def guardedProgress (expected actual : Lease) (now heartbeat duration : Nat) : Lease :=
  if actual.expires ≤ now + heartbeat then renew expected actual now (now + duration)
  else actual

theorem guarded_progress_extends_live_lease (lease : Lease) (now heartbeat duration : Nat)
    (live : now < lease.expires) (near : lease.expires ≤ now + heartbeat) :
    (guardedProgress lease lease now heartbeat duration).expires = now + duration := by
  simp [guardedProgress, renew, live, near]

theorem guarded_progress_cannot_revive_expired_lease (expected actual : Lease)
    (now heartbeat duration : Nat) (expired : actual.expires ≤ now) :
    guardedProgress expected actual now heartbeat duration = actual := by
  unfold guardedProgress
  split
  · exact retried_heartbeat_cannot_revive_expired_lease expected actual now (now + duration) expired
  · rfl

end Maryk.SchemaMigrationLease
