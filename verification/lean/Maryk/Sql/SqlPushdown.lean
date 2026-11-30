import Std

namespace Maryk.SqlPushdown

inductive Truth where
  | yes | no | unknown
  deriving DecidableEq

/-- The evaluator skips the right side of AND exactly when the left side is false. -/
def lazyAnd {Error : Type} : Except Error Truth → Except Error Truth → Except Error Truth
  | .error error, _ => .error error
  | .ok .no, _ => .ok .no
  | .ok .yes, right => right
  | .ok .unknown, .error error => .error error
  | .ok .unknown, .ok .no => .ok .no
  | .ok .unknown, .ok _ => .ok .unknown

/-- WHERE observes matching rows and evaluation errors. False and unknown do
    not produce a row, but their effect on evaluation can differ. -/
def observed {Error Row : Type} (row : Row) : Except Error Truth → Option (Except Error Row)
  | .error error => some (.error error)
  | .ok .yes => some (.ok row)
  | .ok _ => none

theorem false_left_can_be_eliminated {Error Row : Type} (row : Row) (right : Except Error Truth) :
    observed row (lazyAnd (.ok .no) right) = none := by
  rfl

theorem unknown_left_can_be_eliminated_if_right_is_total {Error Row : Type}
    (row : Row) (right : Truth) :
    observed row (lazyAnd (.ok .unknown) (.ok right : Except Error Truth)) = none := by
  cases right <;> rfl

theorem unknown_left_keeps_right_error {Error Row : Type} (row : Row) (failure : Error) :
    observed row (lazyAnd (.ok .unknown) (.error failure)) = some (.error failure) := by
  rfl

def equality {Value : Type} [DecidableEq Value] (left right : Option Value) : Truth :=
  match left, right with
  | some a, some b => if a = b then .yes else .no
  | _, _ => .unknown

/-- A NULL equality key in a hash join is still an input to a fallible ON predicate. -/
theorem null_join_key_does_not_short_circuit {Value Error Row : Type} [DecidableEq Value]
    (rowPair : Row) (key : Option Value) (failure : Error) :
    observed rowPair (lazyAnd (.ok (equality none key)) (.error failure)) = some (.error failure) := by
  cases key <;> rfl

/-- Removing rows before evaluating the residual preserves both results and
    errors when each removed row was observationally irrelevant. -/
theorem candidate_filter_preserves_observations {Error Row : Type}
    (rows : List Row) (candidate : Row → Bool) (original : Row → Except Error Truth)
    (safe : ∀ row, candidate row = false → observed row (original row) = none) :
    (rows.filter candidate).filterMap (fun row => observed row (original row)) =
      rows.filterMap (fun row => observed row (original row)) := by
  induction rows with
  | nil => rfl
  | cons row rest ih =>
    cases keep : candidate row
    · simp [keep, safe row keep, ih]
    · cases result : observed row (original row) <;> simp [keep, result, ih]

/-- The original predicate evaluates its operand for each row it reaches. -/
def evaluateByRow {Error Row Operand : Type} (rows : List Row) (operand : Except Error Operand)
    (predicate : Row → Operand → Except Error Truth) : List (Except Error Row) :=
  rows.filterMap fun row => observed row (operand.bind (predicate row))

/-- Candidate construction runs before requesting any rows from the store. -/
def prepareBeforeReading {Error Row Operand : Type} (rows : List Row) (operand : Except Error Operand)
    (predicate : Row → Operand → Except Error Truth) : List (Except Error Row) :=
  match operand with
  | .error failure => [.error failure]
  | .ok value => rows.filterMap fun row => observed row (predicate row value)

theorem total_operand_can_be_prepared_before_reading {Error Row Operand : Type}
    (rows : List Row) (operand : Except Error Operand) (predicate : Row → Operand → Except Error Truth)
    (value : Operand) (total : operand = .ok value) :
    prepareBeforeReading rows operand predicate = evaluateByRow rows operand predicate := by
  subst operand
  rfl

theorem universally_safe_preparation_requires_total_operand {Error Row Operand : Type}
    (operand : Except Error Operand) (predicate : Row → Operand → Except Error Truth)
    (safe : ∀ rows, prepareBeforeReading rows operand predicate = evaluateByRow rows operand predicate) :
    ∃ value, operand = .ok value := by
  cases operand with
  | ok value => exact ⟨value, rfl⟩
  | error failure => simpa [prepareBeforeReading, evaluateByRow] using safe []

example :
    let operand : Except String Nat := .error "division by zero"
    let predicate : Nat → Nat → Except String Truth := fun _ _ => .ok .yes
    evaluateByRow [] operand predicate = [] ∧
    prepareBeforeReading [] operand predicate = [.error "division by zero"] := by
  constructor <;> rfl

/-- A native filter keeping only TRUE can hide division by zero on a NULL row. -/
example :
    ([0].filter (fun _ => false)).filterMap (fun row =>
      observed row (lazyAnd (.ok .unknown) (.error "division by zero"))) = [] ∧
    [0].filterMap (fun row => observed row (lazyAnd (.ok .unknown) (.error "division by zero"))) =
      [Except.error "division by zero"] := by constructor <;> rfl

/-- Compare delegated selection with a direct filter over primary rows. The
    resolved index must cover every qualifying row. Ordering and limiting are
    a shared operation after selection. -/
theorem delegated_ordered_scan_preserves_primary_selection {Row : Type}
    (primary : List Row) (qualifies resolvedCoverage : Row → Bool)
    (orderAndLimit : List Row → List Row)
    (covers : ∀ row ∈ primary, qualifies row = true → resolvedCoverage row = true) :
    orderAndLimit ((primary.filter resolvedCoverage).filter qualifies) =
      orderAndLimit (primary.filter qualifies) := by
  have complete : (primary.filter qualifies).filter resolvedCoverage = primary.filter qualifies :=
    List.filter_eq_self.mpr fun row selected =>
      covers row (List.mem_filter.mp selected).1 (List.mem_filter.mp selected).2
  rw [List.filter_filter] at complete ⊢
  simpa only [Bool.and_comm] using congrArg orderAndLimit complete

private structure RankRow where
  rank : Option Nat
  secondary : Option Nat

/-- Both qualifying rows have a rank, but the first matching compound index
    drops the row whose second component is absent. The two ranks are already
    in ascending order. -/
theorem sparse_compound_order_omits_qualified_primary_row :
    let complete : RankRow := ⟨some 1, some 10⟩
    let sparse : RankRow := ⟨some 2, none⟩
    let primary := [complete, sparse]
    let qualifies : RankRow → Bool := fun _ => true
    let singletonCoverage : RankRow → Bool := fun row => row.rank.isSome
    let compoundCoverage : RankRow → Bool := fun row => row.rank.isSome && row.secondary.isSome
    (primary.filter singletonCoverage).filter qualifies = primary.filter qualifies ∧
    (primary.filter compoundCoverage).filter qualifies = [complete] ∧
    primary.filter qualifies = [complete, sparse] := by
  exact ⟨rfl, rfl, rfl⟩

structure EnumOperand where
  domain : Nat
  index : Nat
  name : String

def projectEnum (domain : Nat) (nameOf : Nat → Option String) (index : Nat) : EnumOperand :=
  ⟨domain, index, (nameOf index).getD "%Unknown"⟩

/-- The adapter validates the name and domain, then resolves by the retained index. -/
def bindEnumIndex (domain : Nat) (resolves : Nat → Bool) (value : EnumOperand) : Option Nat :=
  if value.domain == domain && resolves value.index then some value.index else none

theorem projected_enum_rebind_selects_exact_primary_rows {Row : Type} (primary : List Row)
    (indexOf : Row → Nat) (domain index : Nat) (nameOf : Nat → Option String)
    (resolves : Nat → Bool) (available : resolves index = true) :
    (bindEnumIndex domain resolves (projectEnum domain nameOf index)).map
      (fun native => primary.filter (fun row => indexOf row == native)) =
    some (primary.filter (fun row => indexOf row == index)) := by
  simp [bindEnumIndex, projectEnum, available]

/-- An expanded enum column needs its definition to bind comparison operands. -/
def bindExpandedEnumIndex (domain : Nat) (definition : Option (Nat → Bool))
    (value : EnumOperand) : Option Nat :=
  definition.bind (fun resolves => bindEnumIndex domain resolves value)

/-- Positions belong to the expanded collection, so repeated enum members
    keep every matching position after rebinding their projected index. -/
theorem expanded_enum_rebind_preserves_positions (entries : List (Nat × Nat))
    (domain index : Nat) (nameOf : Nat → Option String)
    (resolves : Nat → Bool) (available : resolves index = true) :
    (bindExpandedEnumIndex domain (some resolves) (projectEnum domain nameOf index)).map
      (fun native => entries.filter (fun entry => entry.2 == native)) =
    some (entries.filter (fun entry => entry.2 == index)) := by
  exact projected_enum_rebind_selects_exact_primary_rows entries Prod.snd
    domain index nameOf resolves available

example : let value := projectEnum 1 (fun _ => none) 513
    let entries := [(1, 513), (2, 1), (3, 513), (4, 617)]
    bindExpandedEnumIndex 1 none value = none ∧
    (bindExpandedEnumIndex 1 (some (fun _ => true)) value).map
      (fun index => entries.filter (fun entry => entry.2 == index)) =
      some [(1, 513), (3, 513)] := by decide

-- Two undeclared cases share a display label, but their stored identities differ.
example : (projectEnum 1 (fun _ => none) 513).name = (projectEnum 1 (fun _ => none) 617).name ∧
    bindEnumIndex 1 (fun _ => true) (projectEnum 1 (fun _ => none) 513) ≠
      bindEnumIndex 1 (fun _ => true) (projectEnum 1 (fun _ => none) 617) := by decide

end Maryk.SqlPushdown
