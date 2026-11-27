import Std

namespace Maryk.EmbeddedSchemaPublication

inductive Change where
  | unchanged
  | publish
  | incompatible
deriving DecidableEq

structure Evidence where
  publication : Bool
  incompatibility : Bool

def record (evidence : Evidence) (change : Change) : Evidence :=
  ⟨evidence.publication || change == .publish,
    evidence.incompatibility || change == .incompatible⟩

def classify (evidence : Evidence) : Change :=
  if evidence.incompatibility then .incompatible
  else if evidence.publication then .publish else .unchanged

/-- The compatibility walk supplies one status for each matched definition
in the stored bundle, including the root. -/
def bundleStatus (walk : List Change) : Change :=
  classify (walk.foldl record ⟨false, false⟩)

theorem walk_accumulates_evidence (walk : List Change) (initial : Evidence) :
    walk.foldl record initial =
      ⟨initial.publication || walk.any (· == .publish),
        initial.incompatibility || walk.any (· == .incompatible)⟩ := by
  induction walk generalizing initial with
  | nil => simp
  | cons first rest ih =>
      simp [List.foldl_cons, ih, record, Bool.or_assoc]

theorem any_nested_publication_reaches_root (walk : List Change)
    (changed : walk.any (· == .publish) = true)
    (compatible : walk.any (· == .incompatible) = false) :
    bundleStatus walk = .publish := by
  simp [bundleStatus, classify, walk_accumulates_evidence, changed, compatible]

theorem incompatible_definition_prevents_automatic_publication (walk : List Change)
    (incompatible : walk.any (· == .incompatible) = true) :
    bundleStatus walk = .incompatible := by
  simp [bundleStatus, classify, walk_accumulates_evidence, incompatible]

def countPublications : List Change → Nat → Nat
  | [], initial => initial
  | first :: rest, initial =>
      countPublications rest (if first == .publish then initial + 1 else initial)

private theorem publication_count_monotone (walk : List Change) (initial : Nat) :
    initial ≤ countPublications walk initial := by
  induction walk generalizing initial with
  | nil => exact Nat.le_refl _
  | cons first rest ih =>
      cases first
      · exact ih initial
      · exact Nat.le_trans (Nat.le_succ initial) (ih (initial + 1))
      · exact ih initial

/-- Each recursive call can compare its entry and exit counters even when
earlier siblings have already required publication. -/
theorem scoped_publication_count (walk : List Change) (initial : Nat) :
    initial < countPublications walk initial ↔ walk.any (· == .publish) = true := by
  induction walk generalizing initial with
  | nil => simp [countPublications]
  | cons first rest ih =>
      cases first
      · exact ih initial
      · simp only [countPublications, List.any_cons]
        change initial < countPublications rest (initial + 1) ↔ true = true
        exact ⟨fun _ => rfl, fun _ =>
          Nat.lt_of_lt_of_le (Nat.lt_succ_self initial) (publication_count_monotone rest (initial + 1))⟩
      · exact ih initial

example : bundleStatus [.unchanged, .unchanged, .publish] = .publish := by decide
example : bundleStatus [.unchanged, .publish, .incompatible] = .incompatible := by decide

end Maryk.EmbeddedSchemaPublication
