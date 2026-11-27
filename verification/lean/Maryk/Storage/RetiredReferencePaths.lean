import Std

namespace Maryk.RetiredReferencePaths

inductive Field where
  | active
  | retired
  | unknown
deriving DecidableEq

abbrev Path := List Nat
abbrev Schema := Path → Nat → Field

/-- Each child index is interpreted in the model at its parent path. -/
def resolve (schema : Schema) : Path → Path → Field
  | _, [] => .active
  | parent, field :: suffix =>
    match schema parent field with
    | .active => resolve schema (parent ++ [field]) suffix
    | .retired => .retired
    | .unknown => .unknown

theorem active_parent_descends (schema : Schema) (parent suffix : Path) (field : Nat)
    (active : schema parent field = .active) :
    resolve schema parent (field :: suffix) = resolve schema (parent ++ [field]) suffix := by
  simp [resolve, active]

theorem retired_ancestor_skips_descendants (schema : Schema) (parent suffix : Path) (field : Nat)
    (retired : schema parent field = .retired) :
    resolve schema parent (field :: suffix) = .retired := by
  simp [resolve, retired]

def readRetained (schema : Schema) (path : Path) : Except Path (Option Path) :=
  match resolve schema [] path with
  | .active => .ok (some path)
  | .retired => .ok none
  | .unknown => .error path

theorem unknown_path_is_still_an_error (schema : Schema) (path : Path)
    (unknown : resolve schema [] path = .unknown) : readRetained schema path = .error path := by
  simp [readRetained, unknown]

private def fixture : Schema
  | [], 1 | [], 2 | [2], 3 => .active
  | [1], 3 => .retired
  | _, _ => .unknown

-- The same numeric index can be retired in one child and live in its sibling.
example : readRetained fixture [1, 3] = .ok none ∧
    readRetained fixture [2, 3] = .ok (some [2, 3]) ∧
    readRetained fixture [1, 4] = .error [1, 4] := ⟨rfl, rfl, rfl⟩

end Maryk.RetiredReferencePaths
