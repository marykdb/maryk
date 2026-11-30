import Std

namespace Maryk.TransferArtifactNames

/-- Stems after portable filename normalization, before the common format extension. -/
def schemaStem (model : List Char) : List Char :=
  if '.' ∈ model then model ++ ['~'] else model

def dataStem (model tail : List Char) : List Char :=
  model ++ ['.'] ++ tail

/-- Kotlin data suffixes are reserved ASCII words, sanitized base64 keys, or a
    key followed by a nonempty marker/digest. They never end in a bare tilde. -/
theorem schema_cannot_alias_data (schemaModel dataModel tail : List Char)
    (suffix : (dataStem dataModel tail).getLast? ≠ some '~') :
    schemaStem schemaModel ≠ dataStem dataModel tail := by
  by_cases dotted : '.' ∈ schemaModel
  · intro equal
    have last := congrArg List.getLast? equal
    simp [schemaStem, dotted] at last
    exact suffix last.symm
  · intro equal
    have plain : schemaModel = dataStem dataModel tail := by
      simpa [schemaStem, dotted] using equal
    exact dotted (by rw [plain]; simp [dataStem])

/-- Adding the same format extension cannot reintroduce a cross-kind alias. -/
theorem same_extension_retains_disjointness
    (schemaModel dataModel tail extension : List Char)
    (suffix : (dataStem dataModel tail).getLast? ≠ some '~') :
    schemaStem schemaModel ++ '.' :: extension ≠ dataStem dataModel tail ++ '.' :: extension := by
  intro alias
  exact schema_cannot_alias_data schemaModel dataModel tail suffix (List.append_cancel_right alias)

example :
    "Person.data".toList = dataStem "Person".toList "data".toList ∧
    schemaStem "Person.data".toList ≠ dataStem "Person".toList "data".toList := by decide

end Maryk.TransferArtifactNames
