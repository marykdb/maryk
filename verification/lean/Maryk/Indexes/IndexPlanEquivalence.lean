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

private theorem candidate_rank_membership {Payload : Type} (qualifies : Nat → Bool)
    (rank : Nat → Nat → Nat) (postings : List Posting) (row : PrimaryRow Payload)
    (coverage : ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members) :
    ∀ candidate, candidate ∈ indexRanks qualifies rank postings row.key ↔
      candidate ∈ primaryRanks qualifies rank row := by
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

theorem canonical_posting_matches_primary {Payload : Type} (qualifies : Nat → Bool)
    (rank : Nat → Nat → Nat) (postings : List Posting) (row : PrimaryRow Payload)
    (coverage : ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members) :
    (indexRanks qualifies rank postings row.key).min? = (primaryRanks qualifies rank row).min? :=
  minimum_uses_membership _ _ (candidate_rank_membership qualifies rank postings row coverage)

/-- An exact primary key or authoritative unique owner restricts the candidate
    to one physical posting. The residual still tests the requested cursor
    boundary and projection-independent predicate. -/
theorem ordered_singleton_restriction_preserves_page (postings : List Posting)
    (lookup : Option Posting) (accept : Posting → Bool) (limit : Nat)
    (covers : ∀ row ∈ postings, accept row = true → lookup = some row) :
    ((postings.filter fun row => decide (lookup = some row)).filter accept).take limit =
      (postings.filter accept).take limit := by
  apply congrArg (List.take limit)
  rw [List.filter_filter]
  apply List.filter_congr
  intro row member
  cases h : accept row
  · simp
  · simp [covers row member h]

-- Resolving a primary row is insufficient when there is no live posting.
example : ([(20, 7)] : List Posting).filter (fun row => decide (some (10, 7) = some row)) = [] := by decide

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

/-- Each conjunct may have a different member witnessing it. The index may
    narrow by any one conjunct and evaluate the complete filter on the row. -/
def matchesMemberConjunction {Payload : Type} (conditions : List (Nat → Bool))
    (row : PrimaryRow Payload) : Bool := conditions.all (fun condition => row.members.any condition)

theorem member_candidate_preserves_every_matching_row {Payload : Type}
    (primary : List (PrimaryRow Payload)) (conditions : List (Nat → Bool))
    (candidate : Nat → Bool) (selected : candidate ∈ conditions) :
    (primary.filter fun row => row.members.any candidate).filter (matchesMemberConjunction conditions) =
      primary.filter (matchesMemberConjunction conditions) := by
  rw [List.filter_filter]
  apply List.filter_congr
  intro row _
  cases accepted : matchesMemberConjunction conditions row
  · simp
  · have candidateMatches : row.members.any candidate = true :=
      List.all_eq_true.mp accepted candidate selected
    simp [candidateMatches]

-- Requiring a common posting would discard a row that has both members.
example : matchesMemberConjunction [(· == 1), (· == 2)] (⟨0, [1, 2], ()⟩ : PrimaryRow Unit) = true ∧
    ([1, 2] : List Nat).any (fun member => (member == 1) && (member == 2)) = false := by decide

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

def anchoredReference {Payload Projected : Type} (primary : List (PrimaryRow Payload))
    (qualifies window : Nat → Bool) (rank : Nat → Nat → Nat)
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected) : List (Result Projected) :=
  query primary residual project fun row => (primaryRanks qualifies rank row).filter window

def anchoredIndexed {Payload Projected : Type} (primary : List (PrimaryRow Payload))
    (postings : List Posting) (qualifies window : Nat → Bool) (rank : Nat → Nat → Nat)
    (residual : PrimaryRow Payload → Bool) (project : Payload → Projected) : List (Result Projected) :=
  query primary residual project fun row => (indexRanks qualifies rank postings row.key).filter window

theorem anchored_index_matches_primary {Payload Projected : Type}
    (primary : List (PrimaryRow Payload)) (postings : List Posting) (qualifies window : Nat → Bool)
    (rank : Nat → Nat → Nat) (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members) :
    anchoredIndexed primary postings qualifies window rank residual project =
      anchoredReference primary qualifies window rank residual project := by
  unfold anchoredIndexed anchoredReference query
  congr 1
  induction primary with
  | nil => rfl
  | cons row rest ih =>
    have best := minimum_uses_membership ((indexRanks qualifies rank postings row.key).filter window)
      ((primaryRanks qualifies rank row).filter window) (fun candidate => by
        simp only [List.mem_filter, candidate_rank_membership qualifies rank postings row (coverage row (by simp))])
    have restEqual := ih (fun other found => coverage other (List.mem_cons_of_mem _ found))
    simp only [List.filterMap_cons]
    rw [best, restEqual]

/-- Each continuation applies the last emitted rank to the fixed original
    window, so every page is the next slice of the independently derived view. -/
theorem anchored_page_matches_primary {Payload Projected : Type}
    (primary : List (PrimaryRow Payload)) (postings : List Posting) (qualifies window : Nat → Bool)
    (rank : Nat → Nat → Nat) (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members)
    (ordered : (anchoredReference primary qualifies window rank residual project).Pairwise (fun a b => a.rank < b.rank))
    (consumed limit : Nat) :
    let expected := anchoredReference primary qualifies window rank residual project
    let cursor := (expected.take consumed).getLast?
    (Pagination.after Result.rank cursor (anchoredIndexed primary postings qualifies window rank residual project)).take limit =
      (expected.drop consumed).take limit := by
  dsimp only
  rw [anchored_index_matches_primary primary postings qualifies window rank residual project coverage,
    Pagination.resume_after_take Result.rank _ consumed ordered]

theorem anchored_pages_reconstruct_primary {Payload Projected : Type}
    (primary : List (PrimaryRow Payload)) (postings : List Posting) (qualifies window : Nat → Bool)
    (rank : Nat → Nat → Nat) (residual : PrimaryRow Payload → Bool) (project : Payload → Projected)
    (coverage : ∀ row ∈ primary, ∀ member, (row.key, member) ∈ postings ↔ member ∈ row.members)
    (ordered : (anchoredReference primary qualifies window rank residual project).Pairwise (fun a b => a.rank < b.rank))
    (sizes : List Nat) (enough : (anchoredReference primary qualifies window rank residual project).length ≤ sizes.sum) :
    Pagination.collectPages Result.rank sizes (anchoredIndexed primary postings qualifies window rank residual project) =
      anchoredReference primary qualifies window rank residual project := by
  rw [anchored_index_matches_primary primary postings qualifies window rank residual project coverage,
    Pagination.pages_equal_reference_prefix Result.rank sizes _ ordered, List.take_of_length_le enough]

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

/-- An explicit start restricts the entries eligible for a record. Filtering
    only the record's globally first entry can hide a later eligible entry. -/
theorem exclusive_start_precedes_posting_selection :
    (indexRanks (fun member => decide (2 < member)) fixtureRank fixturePostings 2).min? = some 42 ∧
      ((indexRanks (fun _ => true) fixtureRank fixturePostings 2).min?).filter
        (fun rank => decide (22 < rank)) = none := by decide

theorem forgetting_original_window_loses_later_record :
    let cursor := some (⟨3, 33, true⟩ : Result Bool)
    Pagination.after Result.rank cursor
      (anchoredIndexed fixture fixturePostings (fun _ => true) (fun rank => decide (22 < rank))
        fixtureRank (·.payload) id) = [⟨2, 42, true⟩] ∧
    Pagination.after Result.rank cursor
      (indexed fixture fixturePostings (fun _ => true) fixtureRank (·.payload) id) = [] := by cbv

end Maryk.IndexPlanEquivalence
