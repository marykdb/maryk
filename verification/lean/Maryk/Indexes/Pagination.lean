import Std

namespace Maryk.Pagination

variable {Row : Type}

def after (rank : Row → Nat) (cursor : Option Row) (rows : List Row) : List Row :=
  match cursor with
  | none => rows
  | some boundary => rows.filter (fun row => decide (rank boundary < rank row))

/-- A full ordering includes the primary key, so ties in the indexed
    properties do not create ties at the continuation boundary. -/
theorem after_last_emitted (rank : Row → Nat) (prefixRows : List Row) (boundary : Row)
    (remaining : List Row)
    (ordered : List.Pairwise (fun a b => rank a < rank b) (prefixRows ++ boundary :: remaining)) :
    after rank (some boundary) (prefixRows ++ boundary :: remaining) = remaining := by
  induction prefixRows with
  | nil =>
    have later := (List.pairwise_cons.mp ordered).1
    have keep : remaining.filter (fun row => decide (rank boundary < rank row)) = remaining :=
      List.filter_eq_self.mpr (fun row found => decide_eq_true (later row found))
    simpa [after] using keep
  | cons row prefixRows ih =>
    obtain ⟨headBefore, tailOrdered⟩ := List.pairwise_cons.mp ordered
    have earlier : rank row < rank boundary := headBefore boundary (by simp)
    have rejected : ¬rank boundary < rank row := by omega
    simpa [after, rejected] using ih tailOrdered

theorem resume_after_take (rank : Row → Nat) (rows : List Row) (size : Nat)
    (ordered : List.Pairwise (fun a b => rank a < rank b) rows) :
    after rank (rows.take size).getLast? rows = rows.drop size := by
  cases cursor : (rows.take size).getLast? with
  | none =>
    have empty := List.getLast?_eq_none_iff.mp cursor
    have join := List.take_append_drop size rows
    rw [empty, List.nil_append] at join
    exact join.symm
  | some boundary =>
    obtain ⟨prefixRows, taken⟩ := List.getLast?_eq_some_iff.mp cursor
    have join : prefixRows ++ boundary :: rows.drop size = rows := by
      simpa [taken, List.append_assoc] using List.take_append_drop size rows
    have matchingOrder : List.Pairwise (fun a b => rank a < rank b) (prefixRows ++ boundary :: rows.drop size) := by
      rw [join]
      exact ordered
    calc
      after rank (some boundary) rows = after rank (some boundary) (prefixRows ++ boundary :: rows.drop size) :=
        congrArg (after rank (some boundary)) join.symm
      _ = rows.drop size :=
        after_last_emitted rank prefixRows boundary (rows.drop size) matchingOrder

def collectPages (rank : Row → Nat) : List Nat → List Row → List Row
  | [], _ => []
  | size :: sizes, rows =>
    let page := rows.take size
    page ++ collectPages rank sizes (after rank page.getLast? rows)

/-- Variable page limits consume exactly the corresponding prefix of a
    fixed snapshot's reference result. -/
theorem pages_equal_reference_prefix (rank : Row → Nat) (sizes : List Nat) (rows : List Row)
    (ordered : List.Pairwise (fun a b => rank a < rank b) rows) :
    collectPages rank sizes rows = rows.take sizes.sum := by
  induction sizes generalizing rows with
  | nil => rfl
  | cons size sizes ih =>
    rw [collectPages, resume_after_take rank rows size ordered, List.sum_cons, List.take_add]
    rw [ih (rows.drop size) (ordered.drop)]

/-- A fixed-width primary key rank orders equal secondary groups without
    overlap with the next group. -/
theorem secondary_tie_break (width groupA groupB keyA keyB : Nat)
    (keyALimit : keyA < width) (keyBLimit : keyB < width) :
    groupA * width + keyA < groupB * width + keyB ↔
      groupA < groupB ∨ (groupA = groupB ∧ keyA < keyB) := by
  constructor
  · intro earlier
    by_cases different : groupA < groupB
    · exact Or.inl different
    · have notLater : ¬ groupB < groupA := by
        intro later
        have bound := Nat.mul_le_mul_right width (show groupB + 1 ≤ groupA by omega)
        rw [Nat.add_mul, Nat.one_mul] at bound
        omega
      have equal : groupA = groupB := by omega
      exact Or.inr ⟨equal, by rw [equal] at earlier; omega⟩
  · intro earlier
    rcases earlier with separate | ⟨equal, earlierKey⟩
    · have bound := Nat.mul_le_mul_right width (show groupA + 1 ≤ groupB by omega)
      rw [Nat.add_mul, Nat.one_mul] at bound
      omega
    · rw [equal]
      omega

/-- A bounded key order can be traversed in reverse with the same page theorem. -/
theorem descending_rank (ceiling first second : Nat) (firstFits : first ≤ ceiling)
    (secondFits : second ≤ ceiling) :
    ceiling - first < ceiling - second ↔ second < first := by
  omega

def canonicalAfter (cursor : Nat) (candidates : List Nat) : Option Nat :=
  candidates.min?.filter (fun rank => decide (cursor < rank))

/-- A row with a canonical position already consumed cannot reappear
    through a later index entry on the next page. -/
theorem consumed_fanout_row_stays_excluded (cursor rank : Nat) (entries : List Nat)
    (canonical : entries.min? = some rank) (consumed : rank ≤ cursor) :
    canonicalAfter cursor entries = none := by
  simp [canonicalAfter, canonical, consumed]

/-- Seeking first and choosing the minimum from the surviving entries
    would emit this same row a second time. -/
example : canonicalAfter 1 [1, 4] = none ∧
    ([1, 4].filter (fun rank => decide (1 < rank))).min? = some 4 := by decide

/-- The same cursor yields different suffixes when the queried view changes. -/
example : after id (some 2) [1, 2, 3, 4] = [3, 4] ∧
    after id (some 2) [1, 2, 4, 5] = [4, 5] := by decide

end Maryk.Pagination
