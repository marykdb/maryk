import Std

namespace Maryk.KeyRotation

structure FieldIdentity where
  model : Nat
  record : Nat
  qualifier : Nat
deriving DecidableEq

structure Envelope where
  key : Nat
  identity : FieldIdentity
  value : Nat
  authenticated : Bool
deriving DecidableEq

/-- The crypto adapter validates the complete payload under the supplied identity. -/
def reads (available : Nat → Bool) (identity : FieldIdentity) (cell : Envelope) : Bool :=
  available cell.key && cell.authenticated && decide (cell.identity = identity)

def rotate (available : Nat → Bool) (target : Nat) (identity : FieldIdentity)
    (cell : Envelope) : Option Envelope :=
  if reads available identity cell then some { cell with key := target } else none

theorem successful_rotation_preserves_value
    (available : Nat → Bool) (target : Nat) (identity : FieldIdentity) (cell result : Envelope)
    (rotated : rotate available target identity cell = some result) :
    result.value = cell.value ∧ result.identity = cell.identity := by
  unfold rotate at rotated
  split at rotated
  · have same := Option.some.inj rotated
    subst result
    exact ⟨rfl, rfl⟩
  · contradiction

theorem retry_of_written_field_is_idempotent
    (available : Nat → Bool) (target : Nat) (identity : FieldIdentity) (cell result : Envelope)
    (targetRead : available target = true)
    (rotated : rotate available target identity cell = some result) :
    rotate available target identity result = some result := by
  unfold rotate at rotated
  split at rotated
  · rename_i accepted
    have same := Option.some.inj rotated
    subst result
    simp [reads] at accepted
    simp [rotate, reads, targetRead, accepted.1.2, accepted.2]
  · contradiction

theorem active_key_id_does_not_bypass_authentication (available : Nat → Bool)
    (identity : FieldIdentity) (cell : Envelope) (invalid : reads available identity cell = false) :
    rotate available cell.key identity cell = none := by
  simp [rotate, invalid]

def verifyBatch (available : Nat → Bool) (target : Nat) (cursor : Nat)
    (records : List (FieldIdentity × Envelope)) : Option Nat := do
  let _ ← records.mapM fun (identity, cell) => rotate available target identity cell
  pure (cursor + records.length)

theorem rejected_batch_cannot_advance (available : Nat → Bool) (target cursor : Nat)
    (before after : List (FieldIdentity × Envelope)) (identity : FieldIdentity) (cell : Envelope)
    (invalid : reads available identity cell = false) :
    verifyBatch available target cursor (before ++ [(identity, cell)] ++ after) = none := by
  simp [verifyBatch, List.mapM_append, rotate, invalid]

def rotateEntry (available : Nat → Bool) (target : Nat) (entry : FieldIdentity × Envelope) :
    Option (FieldIdentity × Envelope) :=
  (entry.1, ·) <$> rotate available target entry.1 entry.2

def rotateRecords (available : Nat → Bool) (target : Nat)
    (records : List (FieldIdentity × Envelope)) : Option (List (FieldIdentity × Envelope)) :=
  records.mapM (rotateEntry available target)

theorem retry_of_written_batch_is_idempotent (available : Nat → Bool) (target : Nat)
    (source written : List (FieldIdentity × Envelope)) (targetRead : available target = true)
    (finished : rotateRecords available target source = some written) :
    rotateRecords available target written = some written := by
  induction source generalizing written with
  | nil =>
      simp [rotateRecords] at finished
      subst written
      rfl
  | cons first rest ih =>
      rcases first with ⟨identity, cell⟩
      have outcome (next : Envelope) (following : List (FieldIdentity × Envelope)) :
          rotateRecords available target ((identity, next) :: following) =
            (rotate available target identity next).bind (fun rotated =>
              (rotateRecords available target following).bind (fun tail => some ((identity, rotated) :: tail))) := by
        cases sent : rotate available target identity next <;>
          simp [rotateRecords, rotateEntry, sent, Option.map_eq_map]
      rw [outcome] at finished
      cases firstWrite : rotate available target identity cell with
      | none => simp [firstWrite] at finished
      | some result =>
          cases restWrite : rotateRecords available target rest with
          | none => simp [firstWrite, restWrite] at finished
          | some rotated =>
              simp [firstWrite, restWrite] at finished
              subst written
              rw [outcome, retry_of_written_field_is_idempotent available target identity cell result targetRead firstWrite,
                ih rotated restWrite]
              rfl

theorem retry_after_persisting_only_a_prefix (available : Nat → Bool) (target : Nat)
    (done remaining written : List (FieldIdentity × Envelope)) (targetRead : available target = true)
    (finishedPrefix : rotateRecords available target done = some written) :
    rotateRecords available target (written ++ remaining) =
      rotateRecords available target (done ++ remaining) := by
  have retry := retry_of_written_batch_is_idempotent available target done written targetRead finishedPrefix
  unfold rotateRecords at retry finishedPrefix
  simp [rotateRecords, List.mapM_append, finishedPrefix, retry]

private def originalIdentity : FieldIdentity := ⟨1, 2, 3⟩
private def differentRecord : FieldIdentity := ⟨1, 4, 3⟩
private def currentPayload : Envelope := ⟨7, originalIdentity, 42, true⟩

-- Trusting only the selector would accept this already-current payload at its wrong identity.
example : currentPayload.key = 7 ∧
    verifyBatch (fun _ => true) 7 0 [(differentRecord, currentPayload)] = none := by decide

/-- Stable lookup tokens are derived from logical identity and plaintext. -/
def stableToken (derive : Nat → Nat → Nat → Nat) (cell : Envelope) : Nat :=
  derive cell.identity.model cell.identity.qualifier cell.value

theorem payload_rotation_preserves_token
    (derive : Nat → Nat → Nat → Nat) (available : Nat → Bool) (target : Nat)
    (identity : FieldIdentity) (cell result : Envelope)
    (rotated : rotate available target identity cell = some result) :
    stableToken derive result = stableToken derive cell := by
  obtain ⟨value, context⟩ := successful_rotation_preserves_value available target identity cell result rotated
  simp [stableToken, value, context]

/-- A writer may proceed only when it covers every registered generation. -/
def mayWrite (registered available : List Nat) : Bool :=
  registered.all (fun token => available.contains token)

theorem missing_generation_fences_writer (registered available : List Nat) (token : Nat)
    (registeredToken : token ∈ registered) (missing : token ∉ available) :
    mayWrite registered available = false := by
  cases check : mayWrite registered available
  · rfl
  · have coverage := (List.all_eq_true.mp check) token registeredToken
    simp [missing] at coverage

def conflicts (candidates : List Nat) (requester : Nat) (claims : List (Nat × Nat)) : Bool :=
  claims.any (fun claim => candidates.contains claim.1 && claim.2 != requester)

theorem retained_token_still_blocks_duplicate
    (candidates : List Nat) (requester token owner : Nat) (claims : List (Nat × Nat))
    (legacyCandidate : token ∈ candidates) (owned : (token, owner) ∈ claims)
    (differentOwner : owner ≠ requester) :
    conflicts candidates requester claims = true := by
  exact List.any_eq_true.mpr ⟨(token, owner), owned, by simp [legacyCandidate, differentOwner]⟩

example : conflicts [2] 9 [(1, 8)] = false ∧ conflicts [2, 1] 9 [(1, 8)] = true := by decide

end Maryk.KeyRotation
