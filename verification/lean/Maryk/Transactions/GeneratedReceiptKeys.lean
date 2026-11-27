import Std

namespace Maryk.GeneratedReceiptKeys

structure Operand (Value : Type) where
  address : Nat
  values : List Value
  deriving DecidableEq

structure Allocation where
  address : Nat
  keys : List Nat
  deriving DecidableEq

def strictlyIncreasing : List Nat → Bool
  | first :: second :: rest => first < second && strictlyIncreasing (second :: rest)
  | _ => true

def restore (operands : List (Operand Value)) (allocations : List Allocation) :
    Option (List (Nat × List (Nat × Value))) :=
  match operands, allocations with
  | [], [] => some []
  | operand :: after, allocation :: remaining =>
    if operand.address = allocation.address ∧ operand.values.length = allocation.keys.length ∧
        strictlyIncreasing allocation.keys = true then
      (restore after remaining).map ((operand.address, allocation.keys.zip operand.values) :: ·)
    else none
  | _, _ => none

theorem accepted_receipt_restores_every_operand_and_preserves_stored_keys
    (operands : List (Operand Value)) (allocations : List Allocation)
    (result : List (Nat × List (Nat × Value))) (accepted : restore operands allocations = some result) :
    result.map (fun (address, pairs) => (address, pairs.map Prod.snd)) =
        operands.map (fun operand => (operand.address, operand.values)) ∧
    result.map (fun (address, pairs) => (address, pairs.map Prod.fst)) =
        allocations.map (fun allocation => (allocation.address, allocation.keys)) := by
  induction operands generalizing allocations result with
  | nil => cases allocations <;> simp_all [restore]
  | cons operand after ih =>
    cases allocations with
    | nil => simp [restore] at accepted
    | cons allocation remaining =>
      simp only [restore] at accepted
      split at accepted
      · rename_i valid
        cases tail : restore after remaining with
        | none => simp [tail] at accepted
        | some rows =>
          have preserved := ih remaining rows tail
          simp only [tail, Option.map_some, Option.some.injEq] at accepted
          subst result
          simp [List.map_snd_zip, List.map_fst_zip, valid.1, valid.2.1, preserved.1, preserved.2]
      · contradiction

theorem omitted_allocation_is_rejected (operand : Operand Value) (others : List (Operand Value)) :
    restore (operand :: others) [] = none := rfl

def advance (latest : Nat → Option Nat) (allocation : Allocation) : Option (Nat → Option Nat) :=
  match allocation.keys.head?, allocation.keys.getLast? with
  | some first, some last =>
    if (latest allocation.address).all (· < first) then
      some fun address => if address = allocation.address then some last else latest address
    else none
  | _, _ => none

theorem repeated_address_cannot_reuse_its_last_key (latest : Nat → Option Nat) (address key : Nat)
    (previous : latest address = some key) (rest : List Nat) :
    advance latest ⟨address, key :: rest⟩ = none := by
  simp [advance, previous]
  cases (key :: rest).getLast? <;> simp

theorem updating_one_address_preserves_all_other_watermarks (latest after : Nat → Option Nat)
    (allocation : Allocation) (other : Nat) (distinct : other ≠ allocation.address)
    (advanced : advance latest allocation = some after) : after other = latest other := by
  unfold advance at advanced
  split at advanced <;> try contradiction
  split at advanced <;> simp_all
  subst after
  simp [distinct]

example : restore [Operand.mk 1 [20, 30], Operand.mk 1 [40]]
    [Allocation.mk 1 [7, 8], Allocation.mk 1 [9]] = some [(1, [(7, 20), (8, 30)]), (1, [(9, 40)])] := by decide

example : restore [Operand.mk 1 [20], Operand.mk 1 [30]] [Allocation.mk 1 [7]] = none := by decide

end Maryk.GeneratedReceiptKeys
