import Maryk.Transactions.ImportedVersionRange

open Maryk.ImportedVersionRange

def main : IO Unit := do
  IO.println "base\tcount\texpected"
  let maxVersion : Nat := 2 ^ 64 - 1
  for count in [1, 2, 3, 20] do
    for base in [0, 12345] ++ (List.range (count + 4)).map (maxVersion - ·) do
      let expected := match resolve none base count with
        | .rejected => "rejected"
        | .dispatch versions => String.intercalate "," (versions.map toString)
        | .receipt version => toString version
      IO.println s!"{base}\t{count}\t{expected}"
