import Std

namespace Maryk.ImportProgress

inductive Observation
  | ready | success | rejected | replyLost
  deriving DecidableEq

structure Progress where
  confirmed : Nat
  rejected : Nat
  unknown : Bool
  deriving DecidableEq

def report (p : Progress) : Observation → Progress
  | .ready => p
  | .success => { p with confirmed := p.confirmed + 1 }
  | .rejected => { p with rejected := p.rejected + 1 }
  | .replyLost => { p with unknown := true }

theorem lost_reply_preserves_confirmed_counts (p : Progress) :
    report p .replyLost = ⟨p.confirmed, p.rejected, true⟩ := rfl

def appendIfAbsent (rows : List Nat) (key : Nat) : List Nat :=
  if key ∈ rows then rows else rows ++ [key]

theorem retry_with_same_key_cannot_insert_a_second_record (rows : List Nat) (key : Nat) :
    appendIfAbsent (appendIfAbsent rows key) key = appendIfAbsent rows key := by
  by_cases present : key ∈ rows <;> simp [appendIfAbsent, present]

-- The store and the caller have different evidence after a lost reply.
def loseReply (rows : List Nat) (key : Nat) (p : Progress) (commit : Bool) :
    List Nat × Progress :=
  (if commit then appendIfAbsent rows key else rows, report p .replyLost)

theorem same_report_can_cover_different_persisted_rows (rows : List Nat) (key : Nat)
    (p : Progress) (fresh : key ∉ rows) :
    (loseReply rows key p true).2 = (loseReply rows key p false).2 ∧
      (loseReply rows key p true).1 ≠ (loseReply rows key p false).1 := by
  refine ⟨rfl, ?_⟩
  change appendIfAbsent rows key ≠ rows
  simp only [appendIfAbsent, ite_eq_right fresh]
  intro equal
  exact fresh (equal ▸ (by simp : key ∈ rows ++ [key]))

end Maryk.ImportProgress
