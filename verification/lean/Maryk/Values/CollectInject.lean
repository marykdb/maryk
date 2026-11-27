import Std

namespace Maryk.CollectInject

inductive Selector (Path : Type) where
  | whole
  | path (value : Path)

inductive DependencyError where
  | noResult
  | missingPath

def resolve {Path Value : Type} (result : Option Value) (select : Selector Path)
    (project : Path → Value → Option Value) : Except DependencyError Value :=
  match result with
  | none => .error .noResult
  | some value =>
    match select with
    | .whole => .ok value
    | .path name =>
      match project name value with
      | some selected => .ok selected
      | none => .error .missingPath

theorem selected_value_exact {Path Value : Type} (whole selected : Value) (path : Path)
    (project : Path → Value → Option Value) (present : project path whole = some selected) :
    resolve (some whole) (.path path) project = .ok selected := by
  simp [resolve, present]

theorem missing_path_has_no_whole_fallback {Path Value : Type} (whole : Value) (path : Path)
    (project : Path → Value → Option Value) (absent : project path whole = none) :
    resolve (some whole) (.path path) project = .error .missingPath := by
  simp [resolve, absent]

theorem empty_selection_can_be_a_value {Path Item : Type} (whole : List Item) (path : Path)
    (project : Path → List Item → Option (List Item)) (empty : project path whole = some []) :
    resolve (some whole) (.path path) project = .ok [] :=
  selected_value_exact whole [] path project empty

structure Progress (State : Type) where
  state : State
  completed : Nat

def run {State : Type} (progress : Progress State) : List (State → Option State) → Progress State
  | [] => progress
  | next :: rest =>
    match next progress.state with
    | none => progress
    | some after => run ⟨after, progress.completed + 1⟩ rest

/-- If the leading requests all succeed, a failed dependency reports exactly
that completed prefix, even when a later operation could change the state. -/
theorem reports_completed_prefix {State : Type} (state after : State) (count : Nat)
    (completed tail : List (State → Option State)) (blocked : State → Option State)
    (executed : completed.foldlM (fun current next => next current) state = some after)
    (failed : blocked after = none) :
    run ⟨state, count⟩ (completed ++ blocked :: tail) = ⟨after, count + completed.length⟩ := by
  induction completed generalizing state count with
  | nil =>
      simp at executed
      subst after
      simp [run, failed]
  | cons first rest ih =>
      cases step : first state with
      | none => simp [step] at executed
      | some updated =>
          simp [step] at executed
          simp [run, step, ih updated (count + 1) executed, Nat.add_assoc, Nat.add_comm 1]

def preflight (deferred mayMutate : Bool) : Bool := !(deferred && mayMutate)

theorem deferred_mutation_batch_rejected (deferred mayMutate : Bool)
    (dependency : deferred = true) (mutation : mayMutate = true) :
    preflight deferred mayMutate = false := by
  simp [preflight, dependency, mutation]

example : resolve (some (17 : Nat)) (.path 2) (fun (_ : Nat) _ => none) =
    .error .missingPath := rfl

example : run ⟨0, 0⟩ [fun state : Nat => some (state + 1), fun _ => none,
    fun state => some (state + 100)] = ⟨1, 1⟩ := rfl

end Maryk.CollectInject
