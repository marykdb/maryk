import Maryk.Replay.OrderedCatchUp

open Maryk.OrderedCatchUp

private inductive RemovalReason
  | membership | softDelete | hardDelete

private structure RemovalEvent where
  reason : RemovalReason
  key : Key
  revision : Revision

private def RemovalEvent.model (event : RemovalEvent) : OpeningRemoval :=
  match event.reason with
  | .membership => .membership event.key
  | _ => .record event.key event.revision

private def RemovalEvent.encode (event : RemovalEvent) : String :=
  let tag := match event.reason with
    | .membership => "N"
    | .softDelete => "S"
    | .hardDelete => "H"
  s!"{tag}:{event.key}:{event.revision}"

private structure SnapshotValue where
  deleted : Bool
  value : Nat

private def encodeRow (row : Row SnapshotValue) : String :=
  let deleted := if row.payload.deleted then "1" else "0"
  s!"{row.key}:{row.lifetime}:{row.revision}:{deleted}:{row.payload.value}"

private def encodeList (values : List String) : String :=
  if values.isEmpty then "-" else String.intercalate "," values

private def layouts (keys : List Key) : List (List Key) :=
  [] :: keys.flatMap fun first =>
    let remaining := keys.erase first
    [first] :: remaining.flatMap fun second =>
      [first, second] :: (remaining.erase second).map fun third => [first, second, third]

private def targetLayouts := layouts [1, 2, 3]

example : targetLayouts.length = 16 ∧ targetLayouts.Nodup := by decide

private def snapshotRows (checkpoint : Revision) (keys : List Key) : List (Row SnapshotValue) :=
  keys.map fun key =>
    ⟨key, key + 3, if key = 3 then checkpoint else key + 7, ⟨key == 2, key + 10⟩⟩

private def vector (checkpoint : Revision) (cached : List Key) (rows : List (Row SnapshotValue))
    (prior : List RemovalEvent) : String :=
  let removals := openingRemovals cached (rows.map Row.key) (prior.map RemovalEvent.model)
  let appendedRemovals := (removals.drop prior.length).map fun event =>
    match event with
    | .membership key => (RemovalEvent.mk .membership key checkpoint).encode
    | .record key revision => s!"unexpected-record:{key}:{revision}"
  let additions := (appendEdits 0 rows).map fun edit =>
    match edit with
    | .trim length => s!"unexpected-trim:{length}"
    | .insert index row =>
      let envelope := snapshotRevisionEnvelope checkpoint row.revision
      let recordRevision := envelope.recordRevision.map toString |>.getD "-"
      let deleted := if row.payload.deleted then "1" else "0"
      s!"A:{row.key}:{envelope.eventRevision}:{row.lifetime}:{recordRevision}:{index}:{deleted}:{row.payload.value}"
  String.intercalate "\t" [toString checkpoint, encodeList (cached.map toString),
    encodeList (rows.map encodeRow), encodeList (prior.map RemovalEvent.encode),
    encodeList (prior.map RemovalEvent.encode ++ appendedRemovals ++ additions)]

def main : IO Unit := do
  IO.println "checkpoint\tcached\trows\tprior\texpected"
  let checkpoint := 12
  for cached in targetLayouts do
    for target in targetLayouts do
      IO.println (vector checkpoint cached (snapshotRows checkpoint target) [])
  -- Restored lifetimes, real deletions, existing membership resets, and repeated declarations.
  let cases : List (List Key × List RemovalEvent) :=
    [([3, 1, 2], [⟨.hardDelete, 1, 2⟩]),
     ([2, 3, 1], [⟨.softDelete, 2, 6⟩, ⟨.membership, 1, 12⟩]),
     ([3, 1, 2, 1, 3], [⟨.hardDelete, 4, 10⟩, ⟨.membership, 2, 12⟩]),
     ([2, 3, 2, 1], [⟨.softDelete, 3, 5⟩, ⟨.hardDelete, 3, 7⟩, ⟨.membership, 4, 12⟩])]
  for (cached, prior) in cases do
    for target in targetLayouts do
      IO.println (vector checkpoint cached (snapshotRows checkpoint target) prior)
  IO.println (vector 0 [3, 1, 3, 2] [] [])
  let upper := 2 ^ 64 - 1
  IO.println (vector upper [1, 3] [⟨3, upper - 5, upper - 2, ⟨true, 42⟩⟩,
    ⟨2, upper, upper, ⟨false, 17⟩⟩] [⟨.hardDelete, 3, upper - 6⟩])
  IO.println (vector (2 ^ 63 + 17) [] [⟨1, 2, 4, ⟨false, 102⟩⟩] [⟨.softDelete, 2, 5⟩])
