import Maryk.Indexes.PrefixBounds

namespace Maryk.HistoricIndexBounds

open Maryk.ScanBounds Maryk.IndexFraming Maryk.PrefixBounds

/-- The historical comparator uses the final eight bytes as a version only
    when both physical operands are longer than the model key. -/
def historicIndexLess (keySize : Nat) (left right : List UInt8) : Bool :=
  if keySize < left.length ∧ keySize < right.length then
    let leftQualifier := left.take (left.length - 8)
    let rightQualifier := right.take (right.length - 8)
    if leftQualifier = rightQualifier then
      byteLexLt (left.drop (left.length - 8)) (right.drop (right.length - 8))
    else byteLexLt leftQualifier rightQualifier
  else byteLexLt left right

/-- Both inclusive lower bounds and exclusive successor bounds use the least version. -/
def prefixBound (prefixBytes : List UInt8) : List UInt8 :=
  prefixBytes ++ List.replicate 8 0

private theorem least_bytes {width : Nat} {bytes suffix : List UInt8}
    (fits : width ≤ bytes.length) :
    byteLexLt (bytes ++ suffix) (List.replicate width 0) = false := by
  induction width generalizing bytes with
  | zero => cases bytes <;> cases suffix <;> rfl
  | succ width ih =>
    cases bytes with
    | nil => simp at fits
    | cons digit remaining =>
      have shorter : width ≤ remaining.length := by simpa using fits
      by_cases zero : digit = 0
      · subst digit
        simpa [List.replicate_succ, byteLexLt] using ih shorter
      · simp [List.replicate_succ, byteLexLt, zero]

private theorem raw_compare_with_padded_bound (qualifier prefixBytes version : List UInt8)
    (room : prefixBytes.length + 8 < qualifier.length) :
    byteLexLt (qualifier ++ version) (prefixBound prefixBytes) = byteLexLt qualifier prefixBytes := by
  induction prefixBytes generalizing qualifier with
  | nil =>
    cases qualifier with
    | nil => simp at room
    | cons digit remaining =>
      exact least_bytes (Nat.le_of_lt room)
  | cons boundary rest ih =>
    cases qualifier with
    | nil => simp at room
    | cons digit remaining =>
      have shorter : rest.length + 8 < remaining.length := by
        simp only [List.length_cons] at room
        omega
      by_cases same : digit = boundary
      · subst digit
        simpa [prefixBound, byteLexLt] using ih remaining shorter
      · simp [prefixBound, byteLexLt, same]

/-- Complete historic index qualifiers include a namespace and a full primary
    key. A row compares below the padded seek probe exactly when its
    qualifier compares below the unpadded prefix. -/
theorem versioned_prefix_bound_order (keySize : Nat) (qualifier prefixBytes version : List UInt8)
    (validQualifier : keySize < qualifier.length) (versionWidth : version.length = 8) :
    historicIndexLess keySize (qualifier ++ version) (prefixBound prefixBytes) =
      byteLexLt qualifier prefixBytes := by
  have leftLong : keySize < (qualifier ++ version).length := by simp [versionWidth]; omega
  by_cases rightLong : keySize < (prefixBound prefixBytes).length
  · unfold historicIndexLess
    rw [ite_eq_left ⟨leftLong, rightLong⟩]
    simp only [List.length_append,
        prefixBound, List.length_replicate, versionWidth, Nat.add_sub_cancel, List.take_left, List.drop_left]
    by_cases same : qualifier = prefixBytes
    · subst qualifier
      have versionBelow : byteLexLt version (List.replicate 8 0) = false := by
        simpa using least_bytes (bytes := version) (suffix := []) (Nat.le_of_eq versionWidth.symm)
      have sameOrder : byteLexLt prefixBytes prefixBytes = false := by
        apply Bool.eq_false_iff.mpr
        intro ordered
        exact Nat.lt_irrefl _ ((fixed_width_byte_order prefixBytes prefixBytes rfl).mp ordered)
      simp only [versionBelow, sameOrder, ite_self]
    · simp [same]
  · simp only [historicIndexLess, rightLong, and_false, ite_false]
    apply raw_compare_with_padded_bound
    simp [prefixBound] at rightLong
    omega

/-- A complete qualifier that extends a prefix survives both boundaries,
    including when a wide model key causes raw comparison against the probe. -/
theorem historic_index_prefix_survives_seek (keySize : Nat) (prefixBytes suffix version : List UInt8)
    (validQualifier : keySize < (prefixBytes ++ suffix).length) (versionWidth : version.length = 8) :
    historicIndexLess keySize (prefixBytes ++ suffix ++ version) (prefixBound prefixBytes) = false ∧
      ∀ ceiling, nextFixed prefixBytes = some ceiling →
        historicIndexLess keySize (prefixBytes ++ suffix ++ version) (prefixBound ceiling) = true := by
  obtain ⟨lower, upper⟩ := suffix_within_prefix_bounds prefixBytes suffix
  refine ⟨?_, ?_⟩
  · rw [versioned_prefix_bound_order _ _ _ _ validQualifier versionWidth, lower]
  · intro ceiling next
    rw [versioned_prefix_bound_order _ _ _ _ validQualifier versionWidth, upper ceiling next]

/-- The first admitted entry in an ascending interval is canonical for its
    key. If materialization declines it, a later entry cannot replace it. -/
def canonicalEntries {Row : Type} (keyOf : Row → Nat) (emits : Row → Bool) :
    List Row → List Nat → List Row
  | [], _ => []
  | row :: rest, seen =>
    let key := keyOf row
    if seen.contains key then canonicalEntries keyOf emits rest seen
    else if emits row then row :: canonicalEntries keyOf emits rest (key :: seen)
    else canonicalEntries keyOf emits rest (key :: seen)

def boundedCanonicalEntries {Row : Type} (keyOf : Row → Nat) (emits : Row → Bool) :
    List Row → List Nat → Nat → List Row
  | [], _, _ => []
  | _ :: _, _, 0 => []
  | row :: rest, seen, limit + 1 =>
    let key := keyOf row
    if seen.contains key then boundedCanonicalEntries keyOf emits rest seen (limit + 1)
    else if emits row then row :: boundedCanonicalEntries keyOf emits rest (key :: seen) limit
    else boundedCanonicalEntries keyOf emits rest (key :: seen) (limit + 1)

theorem bounded_historic_window_matches_full_prefix {Row : Type}
    (keyOf : Row → Nat) (emits : Row → Bool) (admitted : List Row)
    (seen : List Nat) (limit : Nat) :
    boundedCanonicalEntries keyOf emits admitted seen limit =
      (canonicalEntries keyOf emits admitted seen).take limit := by
  induction admitted generalizing seen limit with
  | nil => cases limit <;> simp [boundedCanonicalEntries, canonicalEntries]
  | cons row rest ih =>
    cases limit with
    | zero => simp [boundedCanonicalEntries]
    | succ limit =>
      by_cases duplicate : keyOf row ∈ seen
      · simp [boundedCanonicalEntries, canonicalEntries, duplicate, ih]
      · by_cases emitted : emits row = true <;>
          simp [boundedCanonicalEntries, canonicalEntries, duplicate, emitted, ih]

theorem earlier_ordered_entry_is_canonical {Row : Type} (rank : Row → Nat) (first : Row)
    (rest : List Row) (ordered : (first :: rest).Pairwise fun left right => rank left ≤ rank right) :
    ∀ later ∈ rest, rank first ≤ rank later :=
  (List.pairwise_cons.mp ordered).1

/-- With distinct, equal-width bases, raw revision suffixes cannot interleave
    their groups or change their order. -/
theorem fixed_index_base_order_ignores_revision (left right leftVersion rightVersion : List UInt8)
    (sameWidth : left.length = right.length) (different : left ≠ right) :
    byteLexLt (left ++ leftVersion) (right ++ rightVersion) = byteLexLt left right := by
  induction left generalizing right with
  | nil =>
    cases right with
    | nil => exact False.elim (different rfl)
    | cons _ _ => simp at sameWidth
  | cons first tail ih =>
    cases right with
    | nil => simp at sameWidth
    | cons second rest =>
      by_cases same : first = second
      · subst second
        have widths : tail.length = rest.length := by simpa using sameWidth
        have distinct : tail ≠ rest := fun equal => different (congrArg (List.cons first) equal)
        simpa [byteLexLt] using ih rest widths distinct
      · simp [byteLexLt, same]

example : boundedCanonicalEntries Prod.fst Prod.snd
    [(1, false), (1, true), (2, true)] [] 1 = [(2, true)] := by decide

end Maryk.HistoricIndexBounds
