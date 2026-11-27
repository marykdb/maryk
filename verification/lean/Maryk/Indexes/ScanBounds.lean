import Std

namespace Maryk.ScanBounds

def byteRank : List UInt8 → Nat
  | [] => 0
  | digit :: rest => digit.toNat * 256 ^ rest.length + byteRank rest

theorem byte_rank_fits (bytes : List UInt8) : byteRank bytes < 256 ^ bytes.length := by
  induction bytes with
  | nil => decide
  | cons digit rest ih =>
    have hd : digit.toNat + 1 ≤ 256 := UInt8.toNat_lt digit
    have hb := Nat.mul_le_mul_right (256 ^ rest.length) hd
    rw [Nat.add_mul, Nat.one_mul] at hb
    simp only [byteRank, List.length_cons, Nat.pow_succ]
    rw [Nat.mul_comm (256 ^ rest.length) 256]
    omega

theorem byte_rank_append (prefixBytes suffixBytes : List UInt8) :
    byteRank (prefixBytes ++ suffixBytes) =
      byteRank prefixBytes * 256 ^ suffixBytes.length + byteRank suffixBytes := by
  induction prefixBytes with
  | nil => simp [byteRank]
  | cons digit rest ih =>
    simp only [List.cons_append, byteRank, List.length_append, ih, Nat.pow_add,
      Nat.add_mul, Nat.mul_assoc, Nat.add_assoc]

/-- Fixed-width unsigned ordering, expressed as the numeric rank of an encoded key. -/
theorem fixed_width_exclusive_cursor (row cursor : Nat) :
    (cursor + 1 ≤ row ↔ cursor < row) ∧
    (∀ previous, cursor = previous + 1 → (row ≤ previous ↔ row < cursor)) ∧
    (cursor = 0 → ¬ row < cursor) := by
  refine ⟨by omega, ?_, by omega⟩
  intro previous adjacent
  omega

/-- A prefix occupies one contiguous bucket of keys with a fixed-width suffix. -/
theorem prefix_bucket (prefixRank bucketWidth row : Nat) (positive : 0 < bucketWidth) :
    row / bucketWidth = prefixRank ↔
      prefixRank * bucketWidth ≤ row ∧ row < (prefixRank + 1) * bucketWidth := by
  rw [Nat.div_eq_iff positive, Nat.add_mul, Nat.one_mul]
  omega

/-- Moving to the next prefix excludes the entire old prefix, including all suffixes. -/
theorem exclusive_prefix_start (prefixRank bucketWidth row : Nat) (positive : 0 < bucketWidth) :
    prefixRank < row / bucketWidth ↔ (prefixRank + 1) * bucketWidth ≤ row := by
  exact Nat.le_div_iff_mul_le positive

/-- The same successor is an exclusive upper bound when the end prefix is included. -/
theorem inclusive_prefix_end (prefixRank bucketWidth row : Nat) (positive : 0 < bucketWidth) :
    row / bucketWidth ≤ prefixRank ↔ row < (prefixRank + 1) * bucketWidth := by
  exact Nat.le_iff_lt_add_one.trans (Nat.div_lt_iff_lt_mul positive)

def byteLexLt : List UInt8 → List UInt8 → Bool
  | [], [] => false
  | [], _ :: _ => true
  | _ :: _, [] => false
  | a :: as, b :: bs => if a == b then byteLexLt as bs else a < b

theorem fixed_width_byte_order (a b : List UInt8) (sameWidth : a.length = b.length) :
    byteLexLt a b = true ↔ byteRank a < byteRank b := by
  induction a generalizing b with
  | nil =>
    cases b with
    | nil => decide
    | cons _ _ => simp at sameWidth
  | cons x xs ih =>
    cases b with
    | nil => simp at sameWidth
    | cons y ys =>
      have width : xs.length = ys.length := Nat.succ.inj sameWidth
      have bx := byte_rank_fits xs
      have bys := byte_rank_fits ys
      rw [← width] at bys
      simp only [byteLexLt, byteRank, ← width]
      split
      · rename_i same
        have eq : x = y := beq_iff_eq.mp same
        subst y
        rw [ih ys width]
        omega
      · rename_i different
        have ne : x ≠ y := fun eq => different (beq_iff_eq.mpr eq)
        have neRank : x.toNat ≠ y.toNat := fun eq => ne (UInt8.toNat_inj.mp eq)
        change decide (x.toNat < y.toNat) = true ↔ _
        rw [decide_eq_true_eq]
        constructor
        · intro lt
          have h := Nat.mul_le_mul_right (256 ^ xs.length) (show x.toNat + 1 ≤ y.toNat by omega)
          rw [Nat.add_mul, Nat.one_mul] at h
          omega
        · intro lt
          by_cases earlier : x.toNat < y.toNat
          · exact earlier
          · have h := Nat.mul_le_mul_right (256 ^ xs.length) (show y.toNat + 1 ≤ x.toNat by omega)
            rw [Nat.add_mul, Nat.one_mul] at h
            omega

/-- Fixed-width predecessor arithmetic has an extra proof obligation on variable-length keys. -/
theorem variable_length_predecessor_gap :
    byteLexLt [1, 1] [1, 1, 9] = true ∧
    byteLexLt [1, 1, 9] [1, 2] = true := by decide

end Maryk.ScanBounds
