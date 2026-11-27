import Std

namespace Maryk.IndexRepairPublication

inductive Phase where
  | ready | checking (revision : Nat) | rebuilding (owner revision : Nat)
  deriving DecidableEq

structure Rebuild where
  unread : List Nat
  written : List Nat
  deriving DecidableEq

structure State where
  revision : Nat
  phase : Phase
  primary : List Nat
  index : List Nat
  rebuild : Option Rebuild := none
  deriving DecidableEq

def expected (primary : List Nat) : List Nat := primary.filter (· > 0)

def startRebuild (primary : List Nat) : Rebuild := ⟨primary, []⟩

def appendPage (work : Rebuild) (count : Nat) : Rebuild :=
  ⟨work.unread.drop count, work.written ++ (work.unread.take count).filter (· > 0)⟩

def CoversPrefix (primary : List Nat) (work : Rebuild) : Prop :=
  ∃ scanned, scanned ++ work.unread = primary ∧ work.written = expected scanned

theorem clearing_starts_with_empty_prefix (primary : List Nat) :
    CoversPrefix primary (startRebuild primary) := ⟨[], rfl, rfl⟩

theorem appending_page_preserves_coverage (primary : List Nat) (work : Rebuild)
    (count : Nat) (covered : CoversPrefix primary work) :
    CoversPrefix primary (appendPage work count) := by
  obtain ⟨scanned, whole, entries⟩ := covered
  refine ⟨scanned ++ work.unread.take count, ?_, ?_⟩
  · simp only [appendPage, List.append_assoc, List.take_append_drop, whole]
  · simp [appendPage, entries, expected]

inductive Action where
  | check | write (row : Nat) | fence (owner : Nat)
  | takeOver (owner : Nat) | clear (owner : Nat) | page (owner count : Nat) | publish (owner : Nat)

-- The persisted phase survives a disconnect. Taking over assigns a fresh owner.
-- The primary representation stands for both the current and retained historical data.
def step (s : State) (a : Action) : Option State :=
  match a, s.phase with
  | .check, .ready => some { s with phase := .checking s.revision }
  | .write row, .ready | .write row, .checking _ =>
    some { s with
      revision := s.revision + 1
      primary := row :: s.primary
      index := if row > 0 then row :: s.index else s.index }
  | .fence owner, .checking revision =>
    if revision = s.revision then some { s with phase := .rebuilding owner revision, rebuild := none } else none
  | .takeOver owner, .rebuilding prior revision =>
    if owner > prior then some { s with phase := .rebuilding owner revision, rebuild := none } else none
  | .clear owner, .rebuilding prior _ =>
    if owner = prior then some { s with index := [], rebuild := some (startRebuild s.primary) } else none
  | .page owner count, .rebuilding prior _ =>
    if owner = prior then s.rebuild.map fun work => { s with rebuild := some (appendPage work count) }
    else none
  | .publish owner, .rebuilding prior revision =>
    if owner = prior ∧ revision = s.revision then
      match s.rebuild with
      | some ⟨[], written⟩ => some { s with phase := .ready, index := written, rebuild := none }
      | _ => none
    else none
  | _, _ => none

theorem stale_check_cannot_install_fence (s : State) (revision owner : Nat)
    (phase : s.phase = .checking revision) (changed : revision ≠ s.revision) :
    step s (.fence owner) = none := by simp [step, phase, changed]

theorem rebuilding_excludes_peer_writes (s : State) (owner revision row : Nat)
    (phase : s.phase = .rebuilding owner revision) :
    step s (.write row) = none := by simp [step, phase]

theorem takeover_revokes_old_publisher (s : State) (old fresh revision : Nat)
    (phase : s.phase = .rebuilding old revision) (newer : old < fresh) :
    ∃ successor, step s (.takeOver fresh) = some successor ∧
      step successor (.publish old) = none := by
  refine ⟨{ s with phase := .rebuilding fresh revision, rebuild := none }, ?_⟩
  simp [step, phase, newer, Nat.ne_of_lt newer]

theorem publish_matches_primary (s next : State) (owner : Nat)
    (covered : ∀ work, s.rebuild = some work → CoversPrefix s.primary work)
    (published : step s (.publish owner) = some next) :
    next.phase = .ready ∧ next.index = expected next.primary := by
  cases phase : s.phase with
  | ready | checking => simp [step, phase] at published
  | rebuilding prior revision =>
    by_cases owns : owner = prior ∧ revision = s.revision
    · cases work : s.rebuild with
      | none => simp [step, phase, owns, work] at published
      | some workState =>
        rcases workState with ⟨unread, written⟩
        cases unread with
        | cons => simp [step, phase, owns, work] at published
        | nil =>
          obtain ⟨scanned, complete, entries⟩ := covered _ work
          simp only [List.append_nil] at complete
          simp [step, phase, owns, work] at published
          subst next
          exact ⟨rfl, entries.trans (congrArg expected complete)⟩
    · simp [step, phase, owns] at published

theorem old_worker_cannot_write_replacement_pages (s : State) (old fresh revision count : Nat)
    (phase : s.phase = .rebuilding fresh revision) (stale : old ≠ fresh) :
    step s (.page old count) = none := by simp [step, phase, stale]

theorem incomplete_rebuild_cannot_publish (s : State) (owner revision row : Nat) (suffix written : List Nat)
    (phase : s.phase = .rebuilding owner revision)
    (pending : s.rebuild = some ⟨row :: suffix, written⟩) :
    step s (.publish owner) = none := by
  simp [step, phase, pending]

theorem write_preserves_repaired_index (s next : State) (row : Nat)
    (healthy : s.index = expected s.primary) (applied : step s (.write row) = some next) :
    next.index = expected next.primary := by
  cases phase : s.phase with
  | rebuilding => simp [step, phase] at applied
  | ready | checking =>
    simp only [step, phase] at applied
    cases applied
    by_cases positive : 0 < row <;> simp [expected, healthy, positive]

-- Each page scans primary rows. Published entries are the concatenation of
-- the page outputs, independent of where the owner divided the scan.
def rebuildPages (pages : List (List Nat)) : List Nat :=
  pages.flatMap expected

theorem rebuild_pages_matches_primary (pages : List (List Nat)) :
    rebuildPages pages = expected pages.flatten := by
  induction pages with
  | nil => rfl
  | cons page rest ih =>
    simp only [rebuildPages, List.flatMap_cons, List.flatten_cons] at ih ⊢
    rw [ih]
    simp [expected]

theorem resumed_pages_match_uninterrupted_scan (pages : List (List Nat)) (n : Nat) :
    rebuildPages (pages.take n) ++ rebuildPages (pages.drop n) = expected pages.flatten := by
  have split : pages.take n ++ pages.drop n = pages := List.take_append_drop n pages
  change (pages.take n).flatMap expected ++ (pages.drop n).flatMap expected = _
  rw [← List.flatMap_append, split]
  exact rebuild_pages_matches_primary pages

private def damaged : State := ⟨4, .ready, [3, 0, 2], [3], none⟩

example : (do
    let checked ← step damaged .check
    let changed ← step checked (.write 5)
    step changed (.fence 1)) = none := by decide

example : (do
    let checked ← step damaged .check
    let interrupted ← step checked (.fence 1)
    let cleared ← step interrupted (.clear 1)
    let partlyBuilt ← step cleared (.page 1 1)
    let reopened ← step partlyBuilt (.takeOver 2)
    let restarted ← step reopened (.clear 2)
    let first ← step restarted (.page 2 2)
    let complete ← step first (.page 2 1)
    let repaired ← step complete (.publish 2)
    some repaired.index) = some [3, 2] := by decide

end Maryk.IndexRepairPublication
