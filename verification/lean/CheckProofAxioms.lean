import Lean
import Maryk

open Lean Elab Command

run_cmd do
  let env ← getEnv
  let foundations := #[``propext, ``Quot.sound, ``Classical.choice]
  let mut checked := 0
  let mut declared : Std.HashMap (String × String) Nat := {}
  for (name, info) in env.constants.toList do
    unless info matches .thmInfo _ do continue
    let some index := env.getModuleIdxFor? name | continue
    let moduleName := env.header.moduleNames[index]!
    unless `Maryk |>.isPrefixOf moduleName do continue
    if let .str _ theoremName := name then
      let key := (moduleName.toString, theoremName)
      declared := declared.insert key (declared.getD key 0 + 1)
    checked := checked + 1
    for dependency in ← collectAxioms name do
      unless foundations.contains dependency do
        logError m!"{moduleName}: theorem {name} depends on disallowed axiom {dependency}"
  let text ← liftIO (IO.FS.readFile "conformance.json")
  let .ok contracts := (Json.parse text).bind Json.getObj? |
    throwError "Cannot read the Lean theorem registry in conformance.json"
  for (moduleName, contract) in contracts.toList do
    let .ok theoremName := contract.getObjValAs? String "theorem" |
      throwError m!"{moduleName}: missing theorem registration"
    unless declared.getD (moduleName, theoremName) 0 == 1 do
      logError m!"{moduleName}: expected one elaborated theorem named {theoremName}"
  logInfo m!"Checked transitive axiom dependencies for {checked} Maryk theorems."
