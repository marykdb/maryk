import Std

namespace Maryk.ImportedVersionRange

def firstUnsafe : Nat := 2 ^ 64 - 2

-- This is Kotlin's subtraction check. Operation count is bounded before use.
def accepts (base count : Nat) : Prop := base < firstUnsafe - count

theorem accepts_exactly_safe_ranges (base count : Nat) :
    accepts base count ↔ base + count < firstUnsafe := by
  unfold accepts
  omega

-- Only an empty, uncommitted read-only opening may substitute a private base.
-- Subsequent previews use this number. Commits always use the datastore clock.
def readOpeningBase (base limit : Nat) : Nat :=
  if firstUnsafe - limit ≤ base then 0 else base

theorem read_opening_leaves_room_for_every_preview (base limit count : Nat)
    (admitted : limit < firstUnsafe) (bounded : count ≤ limit) :
    accepts (readOpeningBase base limit) count := by
  rw [accepts_exactly_safe_ranges]
  unfold readOpeningBase
  split <;> omega

theorem read_opening_preserves_ordinary_clock (base limit : Nat)
    (room : accepts base limit) : readOpeningBase base limit = base := by
  exact ite_eq_right (Nat.not_le_of_lt room)

theorem imported_range_has_ordered_members_and_snapshot_room
    (imported snapshot base count i j : Nat)
    (observed : imported < snapshot) (reserved : snapshot < base)
    (accepted : accepts base count) (order : i < j) (last : j < count) :
    imported < base + i + 1 ∧ base + i + 1 < base + j + 1 ∧
    base + j + 1 < firstUnsafe ∧ base + j + 1 + 2 < 2 ^ 64 := by
  have safe := (accepts_exactly_safe_ranges base count).mp accepted
  unfold firstUnsafe at *
  omega

def dispatch (base count : Nat) : List Nat :=
  if base < firstUnsafe - count then (List.range count).map (base + · + 1) else []

theorem exhausted_range_dispatches_no_member (base count : Nat)
    (exhausted : firstUnsafe ≤ base + count) : dispatch base count = [] := by
  have rejected : ¬ accepts base count := fun accepted =>
    (Nat.not_lt_of_ge exhausted) ((accepts_exactly_safe_ranges base count).mp accepted)
  change ¬ base < firstUnsafe - count at rejected
  simp only [dispatch, ite_eq_right rejected]

inductive Outcome where
  | receipt (version : Nat) | rejected | dispatch (versions : List Nat)
  deriving DecidableEq

-- An already published receipt is an outcome even if no fresh revision exists.
def resolve (receipt : Option Nat) (base count : Nat) : Outcome :=
  match receipt with
  | some version => .receipt version
  | none => if base < firstUnsafe - count then .dispatch (dispatch base count) else .rejected

theorem existing_receipt_survives_exhaustion (version base count : Nat) :
    resolve (some version) base count = .receipt version := rfl

theorem missing_receipt_and_exhaustion_rejects (base count : Nat)
    (exhausted : firstUnsafe ≤ base + count) : resolve none base count = .rejected := by
  have rejected : ¬ base < firstUnsafe - count := fun accepted =>
    (Nat.not_lt_of_ge exhausted) ((accepts_exactly_safe_ranges base count).mp accepted)
  simp only [resolve, ite_eq_right rejected]

-- A saturated clock supplies an exhausted base so receipt lookup still runs.
def transactionBase (floor : Nat) : Nat :=
  min (2 ^ 64 - 1) (floor + 1)

theorem saturated_clock_preserves_receipt_or_rejects
    (receipt : Option Nat) (count : Nat) :
    resolve receipt (transactionBase (2 ^ 64 - 1)) count =
      receipt.elim .rejected .receipt := by
  cases receipt with
  | some version => rfl
  | none =>
    apply missing_receipt_and_exhaustion_rejects
    unfold transactionBase firstUnsafe
    omega

example : resolve (some 10) (2 ^ 64 - 1) 2 = .receipt 10 := by decide
example : resolve none (2 ^ 64 - 1) 2 = .rejected := by decide

example : dispatch (2 ^ 64 - 5) 3 = [] := by decide
example : dispatch (2 ^ 64 - 6) 3 = [2 ^ 64 - 5, 2 ^ 64 - 4, 2 ^ 64 - 3] := by decide

end Maryk.ImportedVersionRange
