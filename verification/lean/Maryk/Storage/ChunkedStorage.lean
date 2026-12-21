import Std

namespace Maryk.ChunkedStorage

def chunkCount (length width : Nat) : Nat := (length + width - 1) / width

def chunkLength (length width index : Nat) : Nat := min width (length - index * width)

theorem index_exists_iff_offset_is_inside (length width index : Nat) (positive : 0 < width) :
    index < chunkCount length width ↔ index * width < length := by
  have complementary : chunkCount length width < index + 1 ↔ length ≤ index * width := by
    unfold chunkCount
    rw [Nat.div_lt_iff_lt_mul positive, Nat.add_mul, Nat.one_mul]
    omega
  omega

theorem each_chunk_is_positive_and_bounded (length width index : Nat) (positive : 0 < width)
    (valid : index < chunkCount length width) :
    0 < chunkLength length width index ∧ chunkLength length width index ≤ width := by
  have inside := (index_exists_iff_offset_is_inside length width index positive).mp valid
  unfold chunkLength
  omega

theorem final_chunk_ends_at_declared_length (length width index : Nat) (positive : 0 < width)
    (last : index + 1 = chunkCount length width) :
    index * width + chunkLength length width index = length := by
  have inside := (index_exists_iff_offset_is_inside length width index positive).mp (by omega)
  have lastOffset : ¬ (index + 1) * width < length := fun insideNext => by
    have valid := (index_exists_iff_offset_is_inside length width (index + 1) positive).mpr insideNext
    omega
  rw [Nat.add_mul, Nat.one_mul] at lastOffset
  simp only [chunkLength]
  omega

/-- Division gives the unique chunk ordinal and offset for every stored byte. -/
theorem each_byte_is_addressable (length width position : Nat) (positive : 0 < width)
    (inside : position < length) :
    position / width < chunkCount length width ∧
      position % width < chunkLength length width (position / width) ∧
      position / width * width + position % width = position := by
  have composed : position / width * width + position % width = position := by
    simpa [Nat.mul_comm] using Nat.div_add_mod position width
  have remainder := Nat.mod_lt position positive
  have existing := (index_exists_iff_offset_is_inside length width (position / width) positive).mpr (by omega)
  exact ⟨existing, by unfold chunkLength; omega, composed⟩

def readPages (readChunk : Nat → Option (List α)) : List Nat → Option (List α)
  | [] => some []
  | index :: rest => do
    let head ← readChunk index
    let tail ← readPages readChunk rest
    pure (head ++ tail)

theorem missing_chunk_rejects_the_record (readChunk : Nat → Option (List α))
    (indices : List Nat) (index : Nat) (required : index ∈ indices) (missing : readChunk index = none) :
    readPages readChunk indices = none := by
  induction indices with
  | nil => simp at required
  | cons current tail ih =>
    rcases List.mem_cons.mp required with same | later
    · subst current
      simp [readPages, missing]
    · simp [readPages, ih later]

example : chunkCount 160001 80000 = 3 ∧ chunkLength 160001 80000 2 = 1 := by decide

/-- A field is split only after its complete encoded current cell exceeds the row budget.
    History stores the same payload without the revision prefix. Sizes are in bytes. -/
theorem inline_or_bounded_parts (payload revision limit width : Nat)
    (positive : 0 < width) (fits : width ≤ limit) :
    (payload + revision ≤ limit ∧ payload ≤ limit) ∨
    (limit < payload + revision ∧ ∀ i < chunkCount payload width,
      0 < chunkLength payload width i ∧ chunkLength payload width i ≤ limit) := by
  by_cases small : payload + revision ≤ limit
  · exact Or.inl ⟨small, by omega⟩
  · refine Or.inr ⟨by omega, ?_⟩
    intro i valid
    obtain ⟨nonempty, bounded⟩ := each_chunk_is_positive_and_bounded payload width i positive valid
    exact ⟨nonempty, Nat.le_trans bounded fits⟩

example : chunkCount 99993 65536 = 2 ∧ chunkLength 99993 65536 1 = 34457 := by decide

example : chunkCount 99993 98304 = 2 ∧ chunkLength 99993 98304 1 = 1689 := by decide
example : chunkCount 786433 98304 = 9 ∧ chunkLength 786433 98304 8 = 1 := by decide

end Maryk.ChunkedStorage
