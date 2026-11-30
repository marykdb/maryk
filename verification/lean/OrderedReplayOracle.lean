import Maryk.Replay.OrderedCatchUp

open Maryk.OrderedCatchUp

set_option autoImplicit false

private def fields (separator : String) (input : String) : List String :=
  if input == "-" then [] else input.splitOn separator

private def joined (separator : String) (values : List String) : String :=
  if values.isEmpty then "-" else String.intercalate separator values

private def requireSome {α : Type} (value : Option α) (message : String) : Except String α :=
  match value with
  | some result => pure result
  | none => throw message

private def nat (value : String) : Except String Nat :=
  requireSome value.toNat? s!"invalid natural number {value}"

private def revision (value : String) : Except String Revision := do
  let n ← nat value
  if n < 2 ^ 64 then pure n else throw s!"revision outside UInt64 {value}"

private def optionalRevision (value : String) : Except String (Option Revision) :=
  if value == "-" then pure none else some <$> revision value

private def bit (value : String) : Except String Bool :=
  match value with
  | "0" => pure false
  | "1" => pure true
  | _ => throw s!"invalid boolean {value}"

private def encodeKeys (keys : List Key) : String := joined "," (keys.map toString)
private def decodeKeys (input : String) : Except String (List Key) := (fields "," input).mapM nat

private def decodeFrame (input : String) : Except String ReconnectFrame :=
  match input.splitOn ":" with
  | ["H", r, keys] => return .header (← decodeKeys keys) (← revision r)
  | ["I", r, rows] => return .reset (← revision r) (← bit rows)
  | ["D", key, r] => return .deletion (← nat key) (← revision r)
  | ["A", key, index, r, record] => return .row (← nat key) (← nat index) (← revision r) (← optionalRevision record)
  | ["L", key, index, r] => return .legacy (← nat key) (← nat index) (← revision r)
  | _ => throw s!"invalid reconnect frame {input}"

private def encodeFrame : ReconnectFrame → String
  | .header keys r => s!"H:{r}:{encodeKeys keys}"
  | .reset r hasRows => s!"I:{r}:{if hasRows then 1 else 0}"
  | .deletion key r => s!"D:{key}:{r}"
  | .row key index r record => s!"A:{key}:{index}:{r}:{record.map toString |>.getD "-"}"
  | .legacy key index r => s!"L:{key}:{index}:{r}"

private def reconnect (state : ReconnectOpening) : List ReconnectFrame → List String
  | [] => []
  | input :: rest =>
    -- Ignore a rejected frame when probing later steps of the same immutable state.
    match state.step input with
    | none => "!" :: reconnect state rest
    | some (next, emitted) =>
      let status := if next.complete then "complete" else "pending"
      (status ++ "|" ++ joined "+" (emitted.map encodeFrame)) :: reconnect next rest

private abbrev Snapshot := Row (Bool × Nat)

private def decodeRow (input : String) : Except String Snapshot :=
  match input.splitOn ":" with
  | [key, lifetime, r, deleted, payload] =>
    return ⟨← nat key, ← revision lifetime, ← revision r, (← bit deleted, ← nat payload)⟩
  | _ => throw s!"invalid snapshot row {input}"

private def decodeRows (input : String) : Except String (List Snapshot) :=
  (fields "," input).mapM decodeRow

private def encodeRow (row : Snapshot) : String :=
  s!"{row.key}:{row.lifetime}:{row.revision}:{if row.payload.1 then 1 else 0}:{row.payload.2}"

private inductive OpeningEvent
  | header (keys : List Key) (checkpoint : Revision)
  | reset (checkpoint : Revision)
  | removal (tag : String) (key : Key) (revision : Revision)
  | addition (index : Nat) (row : Snapshot) (envelope : SnapshotRevisionEnvelope)

private def removalModel (tag : String) (key : Key) (r : Revision) : OpeningRemoval :=
  if tag == "N" then .membership key else .record key r

private def decodeRemoval (input : String) : Except String OpeningEvent :=
  match input.splitOn ":" with
  | [tag, key, r] =>
    if tag == "N" || tag == "S" || tag == "H" then return .removal tag (← nat key) (← revision r)
    else throw s!"invalid removal kind {tag}"
  | _ => throw s!"invalid opening removal {input}"

private def encodeOpening : OpeningEvent → String
  | .header keys cp => s!"H:{cp}:{encodeKeys keys}"
  | .reset cp => s!"I:{cp}"
  | .removal tag key r => s!"{tag}:{key}:{r}"
  | .addition index row envelope =>
    let source := envelope.recordRevision.map toString |>.getD "-"
    s!"A:{row.key}:{index}:{envelope.eventRevision}:{source}:{row.lifetime}:{if row.payload.1 then 1 else 0}:{row.payload.2}"

private def applyOpening (cache : List Snapshot) : OpeningEvent → Except String (List Snapshot)
  | .header .. => pure cache
  | .reset .. => pure []
  | .removal tag key r => pure (applyOpeningRemovals cache [removalModel tag key r])
  | .addition index row envelope =>
    requireSome (applyEdit cache (.insert index { row with revision := effectiveRecordRevision envelope }))
      s!"insertion {index} exceeds cache size {cache.length}"

private def openingPrefixes (cache : List Snapshot) : List OpeningEvent → Except String (List String)
  | [] => pure []
  | event :: rest => do
    let next ← applyOpening cache event
    let step := encodeOpening event ++ "|" ++ joined "," (next.map encodeRow)
    return step :: (← openingPrefixes next rest)

private def additions (checkpoint : Revision) (rows : List Snapshot) : List OpeningEvent :=
  rows.zipIdx.map fun (row, index) =>
    .addition index row (snapshotRevisionEnvelope checkpoint row.revision)

private def scanOpening (checkpoint : Revision) (cache rows : List Snapshot)
    (prior : List OpeningEvent) : Except String (List String) := do
  let priorModel := prior.filterMap fun event => match event with
    | .removal tag key r => some (removalModel tag key r)
    | _ => none
  let removals := (openingRemovals (cache.map Row.key) (rows.map Row.key) priorModel).drop prior.length
  let resets ← removals.mapM fun
    | .membership key => pure (.removal "N" key checkpoint)
    | .record .. => throw "opening plan produced an unexpected record deletion"
  openingPrefixes cache (prior ++ resets ++ additions checkpoint rows)

private def pointOpening (observed fromVersion : Revision) (toVersion : Option Revision)
    (keys : List Key) (cache rows : List Snapshot) : Except String (List String) := do
  let checkpoint := min (toVersion.getD (2 ^ 64 - 1)) (max observed (fromVersion - 1))
  let selected := points rows keys (fun _ => true) id
  openingPrefixes cache (.header (selected.map Row.key) checkpoint :: .reset checkpoint :: additions checkpoint selected)

private def evaluate (input : String) : Except String (List String) :=
  match input.splitOn "\t" with
  | ["R", mode, checkpoint, frames] => do
    let point ← match mode with
      | "point" => pure true
      | "scan" => pure false
      | _ => throw s!"invalid reconnect mode {mode}"
    return reconnect ⟨← revision checkpoint, point, none, 0⟩ (← (fields "/" frames).mapM decodeFrame)
  | ["S", checkpoint, cache, rows, prior] => do
    scanOpening (← revision checkpoint) (← decodeRows cache) (← decodeRows rows)
      (← (fields "," prior).mapM decodeRemoval)
  | ["P", observed, fromVersion, toVersion, keys, cache, rows] => do
    pointOpening (← revision observed) (← revision fromVersion) (← optionalRevision toVersion)
      (← decodeKeys keys) (← decodeRows cache) (← decodeRows rows)
  | _ => throw "invalid ordered replay trace"

def main : IO Unit := do
  let input ← IO.getStdin
  let output ← IO.getStdout
  let mut lineNumber := 0
  repeat
    let line ← input.getLine
    if line.isEmpty then break
    lineNumber := lineNumber + 1
    match evaluate line.trimAsciiEnd.toString with
    | .ok steps => output.putStrLn (joined "/" steps)
    | .error reason => throw (IO.userError s!"trace {lineNumber}: {reason}")
