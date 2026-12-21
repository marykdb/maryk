import Std

namespace Maryk.EqualityIndexPlanning

/-- A source denotes the complete property path. Encoding distinguishes e.g. reversed storage. -/
structure Part where
  source : Nat
  encoding : Nat
  split : Bool
  wildcard : Bool
  deriving DecidableEq

abbrev Index := List Part

/-- The first equality match may use membership, but a token need not exist. -/
def bound (pairs : List Nat) (idx : Index) : Bool :=
  idx.all fun p => !p.split && pairs.contains p.source

/-- A matching record must supply at least one posting for every component.
    The storage layer combines component postings and rechecks the full filter. -/
theorem bound_has_postings (pairs : List Nat) (idx : Index) (emits : Part → Prop)
    (stored : ∀ p ∈ idx, p.split = false → p.source ∈ pairs → emits p)
    (h : bound pairs idx = true) : ∀ p ∈ idx, emits p := by
  intro p hp
  have b := List.all_eq_true.mp h p hp
  simp at b
  exact stored p hp b.1 b.2

-- Matching the source alone would accept a tokenless string.
example : let token : Part := ⟨1, 0, true, false⟩
          token.source ∈ [1] ∧ bound [1] [token] = false := by decide

/-- Compare every later tuple to the original match, never to an intermediate winner. -/
def eligible (pairs : List Nat) (first idx : Index) : Bool :=
  bound pairs idx && first.all (fun p => idx.contains p) &&
  idx.all (fun p => !p.wildcard) && decide (idx.map Part.source).Nodup

theorem eligible_length (pairs : List Nat) (first idx : Index)
    (h : eligible pairs first idx = true) : idx.length ≤ pairs.length := by
  simp only [eligible, Bool.and_eq_true, decide_eq_true_eq] at h
  have sub : idx.map Part.source ⊆ pairs := by
    intro x hx
    obtain ⟨p, hp, rfl⟩ := List.mem_map.mp hx
    have b := List.all_eq_true.mp h.1.1.1 p hp
    simp at b
    exact b.2
  simpa using h.2.length_le_of_subset sub

/-- Exhaustive reference scan. Strict improvement retains the earliest declaration on ties. -/
def prefer (best idx : Index) : Index :=
  if best.length < idx.length then idx else best

/-- The optimized scan can stop when no longer tuple can be bound. -/
def select (pairs : List Nat) (first best : Index) : List Index → Index
  | [] => best
  | idx :: rest =>
    if best.length < idx.length && idx.length ≤ pairs.length && eligible pairs first idx then
      if idx.length = pairs.length then idx else select pairs first idx rest
    else select pairs first best rest

private theorem saturated (pairs : List Nat) (first best : Index) (rest : List Index)
    (full : best.length = pairs.length) :
    (rest.filter (eligible pairs first)).foldl prefer best = best := by
  induction rest with
  | nil => rfl
  | cons idx rest ih =>
    by_cases ok : eligible pairs first idx = true
    · have small := eligible_length pairs first idx ok
      have no : ¬ best.length < idx.length := by omega
      simp [ok, prefer, no, ih]
    · simp [ok, ih]

theorem early_exit_matches_exhaustive (pairs : List Nat) (first best : Index) (rest : List Index) :
    select pairs first best rest = (rest.filter (eligible pairs first)).foldl prefer best := by
  induction rest generalizing best with
  | nil => rfl
  | cons idx rest ih =>
    by_cases ok : eligible pairs first idx = true
    · have small := eligible_length pairs first idx ok
      by_cases longer : best.length < idx.length
      · by_cases full : idx.length = pairs.length
        · have better : best.length < pairs.length := by omega
          simp [select, ok, better, full, prefer, saturated pairs first idx rest full]
        · simp [select, ok, small, longer, full, prefer, ih]
      · simp [select, ok, longer, prefer, ih]
    · simp [select, ok, ih]

theorem selected_has_postings (pairs : List Nat) (first best : Index) (rest : List Index)
    (emits : Part → Prop)
    (stored : ∀ p : Part, p.split = false → p.source ∈ pairs → emits p)
    (initial : bound pairs best = true) :
    ∀ p ∈ select pairs first best rest, emits p := by
  have safe : bound pairs (select pairs first best rest) = true := by
    clear stored
    induction rest generalizing best with
    | nil => exact initial
    | cons idx rest ih =>
      rw [select]
      split
      · rename_i h
        simp only [Bool.and_eq_true, eligible] at h
        have next := h.2.1.1.1
        split
        · exact next
        · exact ih idx next
      · exact ih best initial
  exact bound_has_postings pairs _ emits (fun p _ => stored p) safe

end Maryk.EqualityIndexPlanning
