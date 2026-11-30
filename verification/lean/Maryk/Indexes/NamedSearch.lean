import Std

namespace Maryk.NamedSearch

abbrev Token := List Char
abbrev TokenTest := Token → Bool

/-- Each clause may find its witness in a different indexed token of the row. -/
def matchesClause (clause : List TokenTest) (tokens : List Token) : Bool :=
  !clause.isEmpty && clause.all (fun test => tokens.any test)

def matchesRow (clauses : List (List TokenTest)) (tokens : List Token) : Bool :=
  clauses.all (fun clause => matchesClause clause tokens)

/-- A wildcard property contributes each member as a candidate token. A
    scalar contributes a singleton and an absent property contributes none. -/
def resolvedClause (clause : List TokenTest) (properties : List (List Token)) : Bool :=
  !clause.isEmpty && clause.all (fun test => properties.any (fun members => members.any test))

theorem resolved_clause_matches_primary_tokens (clause : List TokenTest) (properties : List (List Token)) :
    resolvedClause clause properties = matchesClause clause (properties.flatMap id) := by
  simp [resolvedClause, matchesClause]

/-- Each stored member belongs to the exact decoded path of its collection. -/
def membersAt (scope : Nat) (stored : List (Nat × Token)) : List Token :=
  (stored.filter (fun entry => entry.1 == scope)).map Prod.snd

theorem scoped_member_has_exact_witness (scope : Nat) (stored : List (Nat × Token)) (test : TokenTest) :
    (membersAt scope stored).any test = true ↔
      ∃ entry ∈ stored, entry.1 = scope ∧ test entry.2 = true := by
  constructor
  · intro matched
    obtain ⟨token, present, accepted⟩ := List.any_eq_true.mp matched
    obtain ⟨entry, inScope, value⟩ := List.mem_map.mp present
    obtain ⟨inStore, encodedScope⟩ := List.mem_filter.mp inScope
    exact ⟨entry, inStore, beq_iff_eq.mp encodedScope, (congrArg test value).trans accepted⟩
  · rintro ⟨entry, inStore, sameScope, accepted⟩
    apply List.any_eq_true.mpr
    exact ⟨entry.2, List.mem_map.mpr ⟨entry, List.mem_filter.mpr ⟨inStore, beq_iff_eq.mpr sameScope⟩, rfl⟩,
      accepted⟩

/-- The old range builder put the regular expression on the anchored index row. -/
def sameEntry (anchor regex : TokenTest) (tokens : List Token) : Bool :=
  tokens.any (fun token => anchor token && regex token)

private def exact (value : String) : TokenTest :=
  fun token => decide (token = value.toList)

example : resolvedClause [exact "later", exact "scalar"]
    [["first".toList, "later".toList], [], ["scalar".toList]] = true := by decide

example : (membersAt 1 [(1, "other".toList), (2, "match".toList)]).any (exact "match") = false := by decide
example : (membersAt 1 [(1, "match".toList), (2, "other".toList)]).any (exact "match") = true := by decide

example : matchesRow [[exact "garcia"], [exact "jose"]]
    ["garcia".toList, "lopez".toList, "jose".toList] = true := by decide

example : sameEntry (exact "garcia") (exact "jose")
    ["garcia".toList, "lopez".toList, "jose".toList] = false := by decide

/-- A selected conjunct may supply an anchor, with its other terms checked
    against sibling entries. Each indexed token is assumed to be available
    at the same snapshot as the primary row. -/
theorem selected_clause_covers_match (clauses : List (List TokenTest))
    (tokens : List Token) (matched : matchesRow clauses tokens = true)
    (clause : List TokenTest) (selected : clause ∈ clauses) :
    matchesClause clause tokens = true := by
  exact List.all_eq_true.mp matched clause selected

theorem selected_anchor_has_entry (clauses : List (List TokenTest))
    (tokens : List Token) (matched : matchesRow clauses tokens = true)
    (clause : List TokenTest) (selected : clause ∈ clauses)
    (anchor : TokenTest) (inClause : anchor ∈ clause) :
    ∃ token ∈ tokens, anchor token = true := by
  have h := selected_clause_covers_match clauses tokens matched clause selected
  have covered := (Bool.and_eq_true_iff.mp h).2
  exact List.any_eq_true.mp (List.all_eq_true.mp covered anchor inClause)

/-- Rechecking the original predicate handles every unselected clause. -/
theorem candidate_and_residual_exact (clauses : List (List TokenTest))
    (tokens : List Token) (clause : List TokenTest) (selected : clause ∈ clauses) :
    (matchesClause clause tokens && matchesRow clauses tokens) = matchesRow clauses tokens := by
  cases h : matchesRow clauses tokens with
  | false => simp
  | true => simp [selected_clause_covers_match clauses tokens h clause selected]

theorem scan_candidates_then_filter {Row : Type} (primary : List Row)
    (tokens : Row → List Token) (clauses : List (List TokenTest))
    (clause : List TokenTest) (selected : clause ∈ clauses) :
    (primary.filter (fun row => matchesClause clause (tokens row))).filter
        (fun row => matchesRow clauses (tokens row)) =
      primary.filter (fun row => matchesRow clauses (tokens row)) := by
  rw [List.filter_filter]
  congr 1
  funext row
  rw [Bool.and_comm]
  exact candidate_and_residual_exact clauses (tokens row) clause selected

/-- Stages are listed outermost first. Each can emit zero or more tokens. -/
abbrev Stage := Token → List Token

def indexTokens : List Stage → List Token → List Token
  | [], values => values
  | stage :: inner, values => (indexTokens inner values).flatMap stage

def searchTokens : List Stage → Token → List Token
  | [], value => [value]
  | stage :: inner, value => (searchTokens inner value).flatMap stage

theorem indexed_tokens_agree_with_search (stages : List Stage) (values : List Token) :
    indexTokens stages values = values.flatMap (searchTokens stages) := by
  induction stages with
  | nil => simp [indexTokens, searchTokens]
  | cons stage inner ih =>
    simp [indexTokens, searchTokens, ih, List.flatMap_assoc]

theorem query_token_has_encoded_entry {Entry : Type}
    (stages : List Stage) (values : List Token) (encode : Token → Entry)
    (source token : Token) (present : source ∈ values)
    (matched : token ∈ searchTokens stages source) :
    encode token ∈ (indexTokens stages values).map encode := by
  rw [indexed_tokens_agree_with_search]
  exact List.mem_map_of_mem (List.mem_flatMap.mpr ⟨source, present, matched⟩)

/-- Descending byte encoding changes index order while preserving the raw
    prefix relation used when resolving the original named-search property. -/
theorem reversed_encoding_preserves_prefix {Byte : Type}
    (complement : Byte → Byte) (undo : ∀ b, complement (complement b) = b)
    (query token : List Byte) :
    (token.map complement).take query.length = query.map complement ↔
      token.take query.length = query := by
  rw [← List.map_take]
  constructor
  · intro encoded
    have decoded := congrArg (List.map complement) encoded
    simpa [List.map_map, Function.comp_def, undo] using decoded
  · intro raw
    rw [raw]

private def splitAtBoundaries (boundary : Char → Bool) : Token → Token → List Token
  | [], reversed => [reversed.reverse]
  | ch :: rest, reversed =>
    if boundary ch then reversed.reverse :: splitAtBoundaries boundary rest []
    else splitAtBoundaries boundary rest (ch :: reversed)

private def split (boundary : Char → Bool) : Stage :=
  fun text => (splitAtBoundaries boundary text []).filter (fun token => !token.isEmpty)

private def words := split (fun ch => ch == ' ' || ch == '-')
private def whitespace := split (· == ' ')

example : indexTokens [whitespace, words] ["Jean-Luc".toList] =
    ["Jean".toList, "Luc".toList] := by decide

example : searchTokens [whitespace] "Jean-Luc".toList ≠
    indexTokens [whitespace, words] ["Jean-Luc".toList] := by decide

end Maryk.NamedSearch
