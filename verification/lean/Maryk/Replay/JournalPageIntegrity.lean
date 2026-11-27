import Std

namespace Maryk.JournalPageIntegrity

structure JournalRow (Event : Type) where
  position : Nat
  decoded : Option Event
  deriving DecidableEq

structure VerifiedPage (Event : Type) where
  cursor : Nat
  events : List Event
  deriving DecidableEq

def checkedRows (rows : List (JournalRow Event)) : Option (List Event) :=
  rows.mapM JournalRow.decoded

/-- A valid row already included in the opening snapshot can be skipped for
    delivery. An unreadable row cannot establish snapshot coverage. -/
def readPage (covered : Event → Bool) (oldCursor : Nat) (rows : List (JournalRow Event)) :
    Option (VerifiedPage Event) :=
  (checkedRows rows).map fun events =>
    ⟨(rows.getLast?).map JournalRow.position |>.getD oldCursor, events.filter (fun event => !covered event)⟩

theorem corrupt_row_blocks_cursor_advance (covered : Event → Bool) (oldCursor : Nat)
    (rows : List (JournalRow Event)) (row : JournalRow Event)
    (inPage : row ∈ rows) (bad : row.decoded = none) :
    readPage covered oldCursor rows = none := by
  have rejected : checkedRows rows = none := by
    induction rows with
    | nil => simp at inPage
    | cons current rest ih =>
      rcases List.mem_cons.mp inPage with same | later
      · subst current
        simp [checkedRows, bad]
      · simp [checkedRows] at ih ⊢
        rw [ih later]
        cases current.decoded <;> simp
  simp [readPage, rejected]

theorem valid_page_preserves_uncovered_order (covered : Event → Bool) (oldCursor : Nat)
    (rows : List (JournalRow Event)) (decoded : List Event) (valid : checkedRows rows = some decoded) :
    (readPage covered oldCursor rows).map VerifiedPage.events =
      some (decoded.filter (fun event => !covered event)) := by
  simp [readPage, valid]

def silentlySkip (rows : List (JournalRow Event)) : List Event :=
  rows.filterMap JournalRow.decoded

-- A corrupt key followed by a valid one cannot be skipped and replaced
-- with the later cursor, even when the later event itself decodes correctly.
example :
    let rows : List (JournalRow Nat) := [⟨1, none⟩, ⟨2, some 20⟩]
    silentlySkip rows = [20] ∧ readPage (fun _ => false) 0 rows = none := by decide

end Maryk.JournalPageIntegrity
