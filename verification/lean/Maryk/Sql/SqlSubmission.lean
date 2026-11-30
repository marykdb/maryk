import Std

namespace Maryk.SqlSubmission

structure Statement where
  program : Nat
  parameters : List Nat
  deriving DecidableEq

/-- Read each statement at its planning step. In the production path, the
    source of those reads is fixed at submission even when planning suspends. -/
def plan (source : Nat → List Statement) : Nat → List Nat → Option (List Statement)
  | _, [] => some []
  | ordinal, time :: times => do
    let statement ← (source time)[ordinal]?
    let rest ← plan source (ordinal + 1) times
    pure (statement :: rest)

theorem owned_batch_plans_the_submitted_pairs (source : Nat → List Statement)
    (submitted ordinal : Nat) (times : List Nat)
    (fits : ordinal + times.length ≤ (source submitted).length) :
    plan (fun _ => source submitted) ordinal times =
      some (((source submitted).drop ordinal).take times.length) := by
  induction times generalizing ordinal with
  | nil => rfl
  | cons time times ih =>
    have current : ordinal < (source submitted).length := by simp at fits; omega
    have later : ordinal + 1 + times.length ≤ (source submitted).length := by simp at fits; omega
    rw [plan, List.getElem?_eq_getElem current]
    rw [ih (ordinal + 1) later]
    rw [List.drop_eq_getElem_cons current]
    rfl

-- The caller can replace a statement or just its operands while planning waits.
private def caller (time : Nat) : List Statement :=
  [⟨0, [100]⟩, if time = 0 then ⟨1, [200]⟩ else ⟨2, [300]⟩]

example : plan caller 0 [0, 1] ≠ plan (fun _ => caller 0) 0 [0, 1] := by decide

end Maryk.SqlSubmission
