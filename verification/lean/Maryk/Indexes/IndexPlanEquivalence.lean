import Maryk.Indexes.Pagination

namespace Maryk.IndexPlanEquivalence

set_option autoImplicit false

structure PrimaryRow (Payload : Type) where
  key : Nat
  members : List Nat
  payload : Payload

abbrev Posting := Nat × Nat

structure Result (Projected : Type) where
  key : Nat
  rank : Nat
  payload : Projected
  deriving DecidableEq

def primaryRanks {Payload : Type} (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (row : PrimaryRow Payload) : List Nat :=
  (row.members.filter qualifies).map (rank row.key)

def candidateRank (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (key : Nat) (posting : Posting) : Option Nat :=
  if posting.1 == key && qualifies posting.2 then some (rank key posting.2) else none

def indexRanks (qualifies : Nat → Bool) (rank : Nat → Nat → Nat) (postings : List Posting)
    (key : Nat) : List Nat :=
  postings.filterMap (candidateRank qualifies rank key)

private theorem minimum_uses_membership (left right : List Nat)
    (sameMembers : ∀ candidate, candidate ∈ left ↔ candidate ∈ right) :
    left.min? = right.min? := by
  cases result : left.min? with
  | none =>
    have empty := List.min?_eq_none_iff.mp result
    symm
    apply List.min?_eq_none_iff.mpr
    apply List.eq_nil_iff_forall_not_mem.mpr
    intro candidate found
    simpa [empty] using (sameMembers candidate).mpr found
  | some minimum =>
    have best := List.min?_eq_some_iff.mp result
    symm
    apply List.min?_eq_some_iff.mpr
    exact ⟨(sameMembers minimum).mp best.1, fun candidate found =>
      best.2 candidate ((sameMembers candidate).mpr found)⟩

theorem canonical_posting_matches_primary {Payload : Type} (qualifies : Nat → Bool)
    (rank : Nat → Nat → Nat) (postings : List Posting) (row : PrimaryRow Payload)
    (coverage : ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members) :
    (indexRanks qualifies rank postings row.key).min? = (primaryRanks qualifies rank row).min? := by
  apply minimum_uses_membership
  intro candidate
  simp only [indexRanks, candidateRank, primaryRanks, List.mem_filterMap, List.mem_map, List.mem_filter]
  constructor
  · rintro ⟨⟨owner, member⟩, present, selected⟩
    by_cases allowed : owner == row.key && qualifies member
    · obtain ⟨equal, qualifiesMember⟩ := Bool.and_eq_true_iff.mp allowed
      have sameKey : owner = row.key := beq_iff_eq.mp equal
      subst owner
      exact ⟨member, ⟨(coverage member).mp present, qualifiesMember⟩, by simpa [qualifiesMember] using selected⟩
    · simp [allowed] at selected
  · rintro ⟨member, ⟨present, qualifiesMember⟩, rfl⟩
    exact ⟨(row.key, member), (coverage member).mpr present, by simp [qualifiesMember]⟩

private theorem sorted_head_is_minimum (candidates : List Nat)
    (ordered : candidates.Pairwise (· ≤ ·)) : candidates.head? = candidates.min? := by
  cases candidates with
  | nil => rfl
  | cons first rest =>
    symm
    apply List.min?_eq_some_iff.mpr
    refine ⟨by simp, fun candidate member => ?_⟩
    rcases List.mem_cons.mp member with rfl | later
    · exact Nat.le_refl _
    · exact (List.pairwise_cons.mp ordered).1 candidate later

theorem first_matching_posting_is_canonical (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (postings : List Posting) (key : Nat)
    (ordered : postings.Pairwise (fun left right => rank left.1 left.2 ≤ rank right.1 right.2)) :
    (indexRanks qualifies rank postings key).head? = (indexRanks qualifies rank postings key).min? := by
  apply sorted_head_is_minimum
  refine ordered.filterMap (candidateRank qualifies rank key) ?_
  intro left right order leftRank leftSelected rightRank rightSelected
  have selectedRank (posting : Posting) (selected : Nat)
      (choice : candidateRank qualifies rank key posting = some selected) :
      rank posting.1 posting.2 = selected := by
    by_cases allowed : posting.1 == key && qualifies posting.2
    · obtain ⟨sameKey, inRange⟩ := Bool.and_eq_true_iff.mp allowed
      have owner : posting.1 = key := beq_iff_eq.mp sameKey
      simpa [candidateRank, owner, inRange] using choice
    · simp [candidateRank, allowed] at choice
  rwa [selectedRank left leftRank leftSelected, selectedRank right rightRank rightSelected] at order

def query {Payload Projected : Type} (primary : List (PrimaryRow Payload))
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (candidateRanks : PrimaryRow Payload → List Nat) : List (Result Projected) :=
  (primary.filterMap fun row =>
    if residual row then
      (candidateRanks row).min?.map fun rank => ⟨row.key, rank, project row.payload⟩
    else none).mergeSort fun left right => decide (left.rank ≤ right.rank)

def reference {Payload Projected : Type} (primary : List (PrimaryRow Payload))
    (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected) : List (Result Projected) :=
  query primary residual project (primaryRanks qualifies rank)

def indexed {Payload Projected : Type} (primary : List (PrimaryRow Payload)) (postings : List Posting)
    (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected) : List (Result Projected) :=
  query primary residual project fun row => indexRanks qualifies rank postings row.key

theorem indexed_matches_reference {Payload Projected : Type} (primary : List (PrimaryRow Payload))
    (postings : List Posting) (qualifies : Nat → Bool) (rank : Nat → Nat → Nat)
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members) :
    indexed primary postings qualifies rank residual project = reference primary qualifies rank residual project := by
  unfold indexed reference query
  congr 1
  induction primary with
  | nil => rfl
  | cons row rest ih =>
    have best := canonical_posting_matches_primary qualifies rank postings row (coverage row (by simp))
    have restEqual := ih (fun other found => coverage other (List.mem_cons_of_mem _ found))
    simp only [List.filterMap_cons]
    rw [best, restEqual]

theorem paginated_index_matches_primary {Payload Projected : Type}
    (primary : List (PrimaryRow Payload)) (postings : List Posting) (qualifies : Nat → Bool)
    (rank : Nat → Nat → Nat) (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members)
    (ordered : (reference primary qualifies rank residual project).Pairwise (fun a b => a.rank < b.rank))
    (sizes : List Nat) :
    Pagination.collectPages Result.rank sizes (indexed primary postings qualifies rank residual project) =
      (reference primary qualifies rank residual project).take sizes.sum := by
  rw [indexed_matches_reference primary postings qualifies rank residual project coverage]
  exact Pagination.pages_equal_reference_prefix Result.rank sizes _ ordered

theorem indexed_page_after_prefix_matches_primary {Payload Projected : Type}
    (primary : List (PrimaryRow Payload)) (postings : List Posting) (qualifies : Nat → Bool)
    (rank : Nat → Nat → Nat) (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members)
    (ordered : (reference primary qualifies rank residual project).Pairwise (fun a b => a.rank < b.rank))
    (consumed limit : Nat) :
    let expected := reference primary qualifies rank residual project
    let cursor := (expected.take consumed).getLast?
    (Pagination.after Result.rank cursor (indexed primary postings qualifies rank residual project)).take limit =
      (expected.drop consumed).take limit := by
  dsimp only
  rw [indexed_matches_reference primary postings qualifies rank residual project coverage,
    Pagination.resume_after_take Result.rank _ consumed ordered]

private def fixture : List (PrimaryRow Bool) :=
  [⟨1, [1], false⟩, ⟨2, [2, 4], true⟩, ⟨3, [3], true⟩, ⟨4, [], true⟩]

private def fixturePostings : List Posting := [(1, 1), (2, 2), (2, 4), (3, 3)]
private def fixtureRank (key member : Nat) : Nat := member * 10 + key

example : Pagination.collectPages Result.rank [1, 2]
    (indexed fixture fixturePostings (fun _ => true) fixtureRank (·.payload) id) =
      [⟨2, 22, true⟩, ⟨3, 33, true⟩] := by cbv

-- Limiting physical candidates first can return an empty page despite later matches.
example : (fixturePostings.take 1).filter (fun posting => posting.1 != 1) = [] ∧
    (reference fixture (fun _ => true) fixtureRank (·.payload) id).length = 2 := by cbv

end Maryk.IndexPlanEquivalence
