import Std

namespace Maryk.OutputPublication

structure TemporaryName where
  occupant : Option Nat
  acquired : Bool
  deriving DecidableEq

def claim (self : Nat) (state : TemporaryName) : TemporaryName :=
  if state.occupant.isNone then ⟨some self, true⟩ else state

def clean (state : TemporaryName) : TemporaryName :=
  if state.acquired then ⟨none, false⟩ else state

def published (_ : TemporaryName) : TemporaryName := ⟨none, false⟩

theorem failed_claim_preserves_the_other_writer (self other : Nat) :
    clean (claim self ⟨some other, false⟩) = ⟨some other, false⟩ := by
  simp [clean, claim]

theorem failed_owned_write_can_remove_its_staging_file (self : Nat) :
    clean (claim self ⟨none, false⟩) = ⟨none, false⟩ := by
  simp [clean, claim]

theorem published_name_can_be_reused_without_late_cleanup (self other : Nat) :
    let moved := published (claim self ⟨none, false⟩)
    clean { moved with occupant := some other } = ⟨some other, false⟩ := by
  simp [published, clean]

structure ManagedOutput where
  visible : Option Nat
  backup : Option Nat
  deriving DecidableEq

def moveToBackup (state : ManagedOutput) : ManagedOutput := ⟨none, state.visible⟩

def finishPublication (staged : Nat) (state : ManagedOutput)
    (publishSucceeded restoreSucceeded : Bool) : ManagedOutput :=
  if publishSucceeded then ⟨some staged, none⟩
  else if restoreSucceeded then ⟨state.backup, none⟩
  else state

theorem failed_publication_preserves_previous_output (previous staged : Nat) (restored : Bool) :
    let recovered := finishPublication staged (moveToBackup ⟨some previous, none⟩) false restored
    recovered.visible = some previous ∨ recovered.backup = some previous := by
  cases restored <;> simp [finishPublication, moveToBackup]

-- Unconditional cleanup after a failed native rollback used to lose both copies.
example :
    let failed := finishPublication 2 (moveToBackup ⟨some 1, none⟩) false false
    { failed with backup := none } = ⟨none, none⟩ := by decide

structure ArchivePublication (Archive : Type) where
  snapshotVerified : Bool
  completionStarted : Bool
  footerWritten : Bool
  cancelled : Bool
  visible : Option Archive
  deriving DecidableEq

inductive ArchiveAction
  | verifySnapshot
  | beginCompletion
  | writeFooter
  | cancel
  | publish

def finishArchive {Archive : Type} (staged : Archive) (state : ArchivePublication Archive) :
    ArchiveAction → ArchivePublication Archive
  | .verifySnapshot => { state with snapshotVerified := true }
  | .beginCompletion =>
    if state.snapshotVerified && !state.cancelled then { state with completionStarted := true }
    else state
  | .writeFooter => { state with footerWritten := state.completionStarted || state.footerWritten }
  | .cancel => { state with cancelled := true }
  | .publish =>
    if state.footerWritten && !state.cancelled then { state with visible := some staged }
    else state

private theorem cancelled_archive_preserves_visibility_and_completion {Archive : Type} (staged : Archive)
    (state : ArchivePublication Archive) (remaining : List ArchiveAction) :
    let after := remaining.foldl (finishArchive staged) (finishArchive staged state .cancel)
    after.visible = state.visible ∧ after.completionStarted = state.completionStarted := by
  induction remaining generalizing state with
  | nil => exact ⟨rfl, rfl⟩
  | cons action tail ih =>
    cases action with
    | verifySnapshot => exact ih { state with snapshotVerified := true }
    | beginCompletion => simpa [finishArchive] using ih state
    | writeFooter => exact ih { state with footerWritten := state.completionStarted || state.footerWritten }
    | cancel => exact ih state
    | publish => simpa [finishArchive] using ih state

/-- Cancellation before publication leaves the previous artifact visible, even
    when the last private write finishes and publication is attempted later. -/
theorem cancelled_archive_preserves_published_output {Archive : Type} (staged : Archive)
    (state : ArchivePublication Archive) (remaining : List ArchiveAction) :
    (remaining.foldl (finishArchive staged) (finishArchive staged state .cancel)).visible = state.visible :=
  (cancelled_archive_preserves_visibility_and_completion staged state remaining).1

theorem cancelled_validation_does_not_enter_writer_completion {Archive : Type} (staged : Archive)
    (state : ArchivePublication Archive) (remaining : List ArchiveAction)
    (beforeCompletion : state.completionStarted = false) :
    (remaining.foldl (finishArchive staged) (finishArchive staged state .cancel)).completionStarted = false :=
  (cancelled_archive_preserves_visibility_and_completion staged state remaining).2.trans beforeCompletion

theorem completed_active_archive_is_published {Archive : Type} (staged : Archive)
    (previous : Option Archive) :
    ([ArchiveAction.verifySnapshot, .beginCompletion, .writeFooter, .publish].foldl (finishArchive staged)
      ⟨false, false, false, false, previous⟩).visible = some staged := rfl

-- The previous writer published whenever the footer write returned.
example :
    let staged : ArchivePublication Nat := ⟨true, true, true, true, some 1⟩
    ({ staged with visible := some 2 } : ArchivePublication Nat).visible ≠
      (finishArchive 2 staged .publish).visible := by decide

end Maryk.OutputPublication
