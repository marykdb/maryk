import Std

namespace Maryk.WildcardFilterTraversal

inductive Selector (Key Kind : Type) where
  | exact (key : Key)
  | wildcard (kind : Kind)

/-- Nodes are present values. A missing child is represented by a failed read.
The terminal value may be an entire collection, including an empty one. -/
structure Primary (Key Kind Node Value : Type) where
  child : Node → Key → Option Node
  members : Node → Kind → List Key
  value : Node → Value

variable {Key Kind Node Value : Type} (primary : Primary Key Kind Node Value)

/-- Visit one concrete child at a time, stopping at the first successful branch. -/
def evaluate (test : Value → Bool) : List (Selector Key Kind) → Node → Bool
  | [], node => test (primary.value node)
  | .exact key :: rest, node =>
      (primary.child node key).any (evaluate test rest)
  | .wildcard kind :: rest, node =>
      (primary.members node kind).any fun key =>
        (primary.child node key).any (evaluate test rest)

def Selector.keys (selector : Selector Key Kind) (members : Kind → List Key) : List Key :=
  match selector with
  | .exact key => [key]
  | .wildcard kind => members kind

/-- Enumerate a concrete path for each branch before applying any predicate. -/
def concretePaths : List (Selector Key Kind) → Node → List (List Key)
  | [], _ => [[]]
  | selector :: rest, node =>
      (selector.keys (primary.members node)).flatMap fun key =>
        match primary.child node key with
        | none => []
        | some child => (concretePaths rest child).map (key :: ·)

/-- Resolve an exact path from the original primary node. -/
def readPath : List Key → Node → Option Value
  | [], node => some (primary.value node)
  | key :: rest, node => (primary.child node key).bind (readPath rest)

/-- Short-circuit evaluation agrees with reading the independently enumerated
exact paths and testing each whole terminal value. -/
theorem evaluate_eq_any_concrete_path (test : Value → Bool)
    (selectors : List (Selector Key Kind)) (node : Node) :
    evaluate primary test selectors node =
      (concretePaths primary selectors node).any fun path => (readPath primary path node).any test := by
  induction selectors generalizing node with
  | nil => simp [evaluate, concretePaths, readPath]
  | cons selector rest ih =>
      have step (key : Key) :
          (primary.child node key).any (evaluate primary test rest) =
            (match primary.child node key with
            | none => []
            | some child => (concretePaths primary rest child).map (key :: ·)).any
              (fun path => (readPath primary path node).any test) := by
        cases h : primary.child node key <;> simp [Function.comp_def, h, readPath, ih]
      cases selector <;> simp [evaluate, concretePaths, Selector.keys, step]

/-- The Kotlin adapter invokes its nullable predicate on a missing exact
prefix. After the first wildcard, unresolved children contribute no candidate. -/
def evaluateFilter (test : Option Value → Bool) : List (Selector Key Kind) → Node → Bool
  | [], node => test (some (primary.value node))
  | .exact key :: rest, node =>
      match primary.child node key with
      | none => test none
      | some child => evaluateFilter test rest child
  | .wildcard kind :: rest, node =>
      evaluate primary (fun value => test (some value)) (.wildcard kind :: rest) node

theorem evaluate_filter_eq_any_concrete_path (test : Option Value → Bool)
    (rejectsMissing : test none = false) (selectors : List (Selector Key Kind)) (node : Node) :
    evaluateFilter primary test selectors node =
      (concretePaths primary selectors node).any fun path => (readPath primary path node).any
        (fun value => test (some value)) := by
  rw [← evaluate_eq_any_concrete_path]
  induction selectors generalizing node with
  | nil => rfl
  | cons selector rest ih =>
      cases selector with
      | wildcard => rfl
      | exact key =>
          cases h : primary.child node key <;> simp [evaluateFilter, evaluate, h, rejectsMissing, ih]

private def sample (keys : List Nat) : Primary Nat Unit Nat (List String) where
  child node key := if node == 0 && key < 3 then some (key + 1) else none
  members node _ := if node == 0 then keys else []
  value
    | 2 => ["a"]
    | 3 => ["b"]
    | _ => []

private def oldFlattened (keys : List Nat) : List String :=
  ((concretePaths (sample keys) [.wildcard ()] 0).filterMap fun path =>
    readPath (sample keys) path 0).flatten

theorem present_empty_matches_exists :
    evaluate (sample [0]) (fun _ => true) [.wildcard ()] 0 = true ∧
      (oldFlattened [0]).isEmpty = true := by decide

theorem missing_child_does_not_match_exists :
    evaluate (sample []) (fun _ => true) [.exact 3] 0 = false := by decide

example : evaluateFilter (sample []) Option.isNone [.exact 3, .wildcard ()] 0 = true ∧
    concretePaths (sample []) [.exact 3, .wildcard ()] 0 = [] := by decide

theorem split_children_do_not_satisfy_one_predicate :
    evaluate (sample [1, 2]) (fun items => items.contains "a" && items.contains "b")
        [.wildcard ()] 0 = false ∧
      ((oldFlattened [1, 2]).contains "a" && (oldFlattened [1, 2]).contains "b") = true := by decide

end Maryk.WildcardFilterTraversal
