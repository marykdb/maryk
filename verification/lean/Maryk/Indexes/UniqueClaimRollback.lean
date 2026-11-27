import Std

namespace Maryk.UniqueClaimRollback

abbrev Owners := Nat → Option Nat

def release (claims : Owners) (owner claim : Nat) : Owners :=
  fun key => if key = claim ∧ claims key = some owner then none else claims key

def acquire (claims : Owners) (owner claim : Nat) : Option Owners :=
  if claims claim = none ∨ claims claim = some owner then
    some (fun key => if key = claim then some owner else claims key)
  else none

def acquireAll (claims : Owners) (owner : Nat) : List Nat → Option Owners
  | [] => some claims
  | key :: rest => (acquire claims owner key).bind fun staged => acquireAll staged owner rest

structure State where
  row : Nat
  claims : Owners
  history : List Nat

def stage (state : State) (owner : Nat) (oldClaims newClaims : List Nat) : Option Owners :=
  acquireAll (oldClaims.foldl (fun claims key => release claims owner key) state.claims) owner newClaims

def publish (state : State) (row : Nat) (staged : Option Owners) : State :=
  match staged with
  | none => state
  | some claims => ⟨row, claims, state.history ++ [row]⟩

theorem releases_preserve_foreign_owner (claims : Owners) (owner other key : Nat)
    (different : owner ≠ other) (foreign : claims key = some other) (released : List Nat) :
    (released.foldl (fun access claim => release access owner claim) claims) key = some other := by
  induction released generalizing claims with
  | nil => exact foreign
  | cons claim rest ih =>
    apply ih
    simp [release, foreign, Ne.symm different]

theorem acquisitions_cannot_take_foreign_claim (claims : Owners) (owner other key : Nat)
    (different : owner ≠ other) (foreign : claims key = some other)
    (requested : List Nat) (included : key ∈ requested) :
    acquireAll claims owner requested = none := by
  induction requested generalizing claims with
  | nil => simp at included
  | cons head tail ih =>
    by_cases same : head = key
    · subst head
      simp [acquireAll, acquire, foreign, Ne.symm different]
    · have inTail : key ∈ tail := (List.mem_cons.mp included).resolve_left (Ne.symm same)
      by_cases available : claims head = none ∨ claims head = some owner
      · simp only [acquireAll, acquire, ite_eq_left available]
        change acquireAll (fun candidate => if candidate = head then some owner else claims candidate) owner tail = none
        exact ih _ (by simp [Ne.symm same, foreign]) inTail
      · simp [acquireAll, acquire, available]

theorem late_conflict_preserves_original_row_all_claims_and_history (state : State)
    (owner other key row : Nat) (oldClaims newClaims : List Nat)
    (different : owner ≠ other) (foreign : state.claims key = some other)
    (included : key ∈ newClaims) :
    publish state row (stage state owner oldClaims newClaims) = state := by
  have held := releases_preserve_foreign_owner state.claims owner other key different foreign oldClaims
  have abort := acquisitions_cannot_take_foreign_claim _ owner other key different held newClaims included
  simp [stage, publish, abort]

end Maryk.UniqueClaimRollback
