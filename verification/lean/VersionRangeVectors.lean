import Maryk.Transactions.ImportedVersionRange

open Maryk.ImportedVersionRange

def main : IO Unit := do
  IO.println "base\tcount\texpected\treadBase"
  let maxVersion : Nat := 2 ^ 64 - 1
  let limit := 2000
  let boundary := firstUnsafe - limit
  for count in [1, 2, 3, 20] do
    for base in [0, 12345, boundary - 1, boundary, boundary + 1] ++ (List.range (count + 4)).map (maxVersion - ·) do
      let expected := match resolve none base count with
        | .rejected => "rejected"
        | .dispatch versions => String.intercalate "," (versions.map toString)
        | .receipt version => toString version
      IO.println s!"{base}\t{count}\t{expected}\t{readOpeningBase base limit}"
