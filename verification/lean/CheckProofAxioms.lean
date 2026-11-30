import Lean
import Maryk

open Lean Elab Command

run_cmd do
  let env ← getEnv
  let foundations := #[``propext, ``Quot.sound, ``Classical.choice]
  let mut checked := 0
  for (name, info) in env.constants.toList do
    unless info matches .thmInfo _ do continue
    let some index := env.getModuleIdxFor? name | continue
    let moduleName := env.header.moduleNames[index]!
    unless `Maryk |>.isPrefixOf moduleName do continue
    checked := checked + 1
    for dependency in ← collectAxioms name do
      unless foundations.contains dependency do
        logError m!"{moduleName}: theorem {name} depends on disallowed axiom {dependency}"
  logInfo m!"Checked transitive axiom dependencies for {checked} Maryk theorems."
