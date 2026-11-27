import Std

namespace Maryk.RetiredChangeReplay

variable {Byte Root Operation : Type}

def readFrame (size : Nat) (bytes : List Byte) : Option (List Byte × List Byte) :=
  if size ≤ bytes.length then some (bytes.take size, bytes.drop size) else none

theorem read_frame_boundary (pair suffix : List Byte) :
    readFrame pair.length (pair ++ suffix) = some (pair, suffix) := by
  simp [readFrame]

theorem reject_truncated_frame (size : Nat) (bytes : List Byte) (truncated : bytes.length < size) :
    readFrame size bytes = none := by
  simp [readFrame, Nat.not_le_of_lt truncated]

def replay (reserved : Root → Bool) (parse : List Byte → Option (Root × Operation)) :
    List Nat → List Byte → Option (List Operation)
  | [], bytes => if bytes.isEmpty then some [] else none
  | size :: sizes, bytes => do
      let (item, rest) ← readFrame size bytes
      let (root, operation) ← parse item
      let tail ← replay reserved parse sizes rest
      pure (if reserved root then tail else operation :: tail)

/-- The oracle projects semantic operations without reading the wire stream. -/
def expected (reserved : Root → Bool) (pairs : List (Root × Operation)) : List Operation :=
  (pairs.filter (fun pair => !(reserved pair.1))).map Prod.snd

theorem framed_replay_matches_projection (reserved : Root → Bool)
    (parse : List Byte → Option (Root × Operation))
    (encode : Root × Operation → List Byte) (pairs : List (Root × Operation))
    (wellFormed : ∀ pair ∈ pairs, parse (encode pair) = some pair) :
    replay reserved parse (pairs.map (fun pair => (encode pair).length)) (pairs.flatMap encode) =
      some (expected reserved pairs) := by
  induction pairs with
  | nil => rfl
  | cons pair tail ih =>
      have tailResult := ih (fun next member => wellFormed next (List.mem_cons_of_mem _ member))
      cases h : reserved pair.1 <;>
        simp [replay, read_frame_boundary, wellFormed pair (by simp), tailResult, expected, h]

def projectRevision (reserved : Root → Bool) (revision : Nat × List (Root × Operation)) :
    Nat × List Operation :=
  (revision.1, expected reserved revision.2)

theorem projection_preserves_revision_order (reserved : Root → Bool)
    (revisions : List (Nat × List (Root × Operation))) :
    (revisions.map (projectRevision reserved)).map Prod.fst = revisions.map Prod.fst := by
  simp [List.map_map, Function.comp_def, projectRevision]

def readSnapshot (reserved : Root → Bool) (creation : Nat)
    (qualifiers : List (Nat × (Root × Operation))) : Nat × List Operation :=
  (qualifiers.foldl (fun latest row => max latest row.1) creation,
    expected reserved (qualifiers.map Prod.snd))

theorem snapshot_projection_preserves_head (first second : Root → Bool) (creation : Nat)
    (qualifiers : List (Nat × (Root × Operation))) :
    (readSnapshot first creation qualifiers).1 = (readSnapshot second creation qualifiers).1 := rfl

-- Dropping the whole mixed revision loses the live operation. A retired-only
-- revision still carries its original checkpoint.
example : projectRevision (· == 2) (7, [(2, 10), (3, 20), (2, 30), (3, 40)]) =
    (7, [20, 40]) := by decide
example : projectRevision (· == 2) (8, [(2, 30)]) = (8, []) := by decide

-- The newest qualifier can be retired while the only returned value is older.
example : readSnapshot (· == 2) 10 [(12, (2, 99)), (11, (1, 20))] =
    (12, [20]) := by decide

end Maryk.RetiredChangeReplay
