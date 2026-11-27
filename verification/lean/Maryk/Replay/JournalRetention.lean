import Std

namespace Maryk.JournalRetention

/-- An active consumer with no acknowledgement protects the journal from
    its start. Expired consumers are removed before computing the floor. -/
def position (cursor : Option Nat) : Nat := cursor.getD 0

def ordinaryFloor : List (Option Nat) → Nat
  | [] => 0
  | first :: [] => position first
  | first :: next :: rest => min (position first) (ordinaryFloor (next :: rest))

theorem ordinary_floor_respects_each_consumer (active : List (Option Nat)) (cursor : Option Nat)
    (present : cursor ∈ active) : ordinaryFloor active ≤ position cursor := by
  induction active with
  | nil => simp at present
  | cons head tail ih =>
    cases tail with
    | nil =>
      simp only [List.mem_singleton] at present
      subst cursor
      exact Nat.le_refl _
    | cons next rest =>
      simp only [List.mem_cons, ordinaryFloor] at present ⊢
      rcases present with equal | remaining
      · subst cursor
        exact Nat.min_le_left ..
      · exact Nat.le_trans (Nat.min_le_right ..) (ih (by simpa only [List.mem_cons] using remaining))

theorem no_acknowledgement_prevents_ordinary_pruning (active : List (Option Nat))
    (unacknowledged : none ∈ active) : ordinaryFloor active = 0 := by
  have bound := ordinary_floor_respects_each_consumer active none unacknowledged
  simp [position] at bound
  exact bound

def deletionFloor (active : List (Option Nat)) (forced : Nat) : Nat := max (ordinaryFloor active) forced

/-- Forced pruning may outrun an acknowledgement. Every lost position is
    then far enough above that acknowledgement for the floor check to report a gap. -/
theorem deleted_unobserved_position_implies_gap (active : List (Option Nat)) (forced entry : Nat)
    (cursor : Option Nat) (present : cursor ∈ active) (unobserved : position cursor < entry)
    (removed : entry ≤ deletionFloor active forced) :
    entry ≤ forced ∧ position cursor < deletionFloor active forced := by
  have ordinary := ordinary_floor_respects_each_consumer active cursor present
  have capped : entry ≤ forced := by
    by_cases precedes : forced ≤ ordinaryFloor active
    · rw [deletionFloor, Nat.max_eq_left precedes] at removed
      omega
    · rw [deletionFloor, Nat.max_eq_right (by omega)] at removed
      exact removed
  exact ⟨capped, Nat.lt_of_lt_of_le unobserved (Nat.le_trans capped (Nat.le_max_right ..))⟩

def consumerFrameLength (length : Nat) : Bool := length == 8 || length == 20

theorem valid_cursor_frame_has_full_key (length : Nat) (readable : consumerFrameLength length = true)
    (acknowledged : 8 < length) : length - 8 = 12 := by
  simp only [consumerFrameLength, Bool.or_eq_true, beq_iff_eq] at readable
  omega

example :
    ordinaryFloor [some 20, none] = 0 ∧ ordinaryFloor [some 20] = 20 ∧
      consumerFrameLength 9 = false := by decide

end Maryk.JournalRetention
