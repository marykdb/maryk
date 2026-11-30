import Maryk.Replay.OrderedCatchUp

open Maryk.OrderedCatchUp

private def encodeFrame : ReconnectFrame → String
  | .header keys revision => s!"H:{revision}:{String.intercalate "," (keys.map toString)}"
  | .reset revision hasRows => s!"I:{revision}:{if hasRows then 1 else 0}"
  | .deletion key revision => s!"D:{key}:{revision}"
  | .row key index revision recordRevision =>
    s!"A:{key}:{index}:{revision}:{recordRevision.map toString |>.getD "-"}"
  | .legacy key index revision => s!"L:{key}:{index}:{revision}"

private def evaluate (state : ReconnectOpening) : List ReconnectFrame → List String
  | [] => []
  | input :: rest => match state.step input with
    | none => "!" :: evaluate state rest
    | some (next, emitted) =>
      let status := if next.complete then "complete" else "pending"
      (status ++ "|" ++ String.intercalate "+" (emitted.map encodeFrame)) :: evaluate next rest

private def vector (point : Bool) (checkpoint : Revision) (frames : List ReconnectFrame) : String :=
  String.intercalate "\t" [
    if point then "point" else "scan", toString checkpoint,
    String.intercalate "/" (frames.map encodeFrame),
    String.intercalate "/" (evaluate ⟨checkpoint, point, none, 0⟩ frames)]

def main : IO Unit := do
  IO.println "mode\tcheckpoint\tinput\tsteps"
  for checkpoint in [0, 10, 2 ^ 64 - 1] do
    for revision in [0, 9, 10, 11, 2 ^ 64 - 1] do
      IO.println (vector false checkpoint [.header [] revision])
      IO.println (vector false checkpoint [
        .header [2, 1, 2] revision, .row 2 0 revision none,
        .row 1 1 revision (some (min 1 revision)), .row 2 2 revision none])
      IO.println (vector true checkpoint [.header [] revision, .reset revision false])
      IO.println (vector true checkpoint [
        .header [2, 2] revision, .deletion 1 0, .reset revision false,
        .row 2 0 revision none, .row 2 1 revision (some 0)])
      IO.println (vector true checkpoint [.header [1] revision, .reset revision true])
      IO.println (vector true checkpoint [.header [1] revision, .legacy 1 0 revision])
  IO.println (vector false 10 [.row 1 0 0 none, .header [1] 0, .row 2 0 0 none,
    .row 1 1 0 none, .row 1 0 0 none])
  IO.println (vector true 10 [.header [1] 0, .reset 0 false, .row 1 0 0 none])
