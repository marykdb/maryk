import Std

namespace Maryk.JournalRetention

/-- An active consumer with no acknowledgement protects the journal from
    its start. Expired consumers are removed before computing the floor. -/
def position (cursor : Option Nat) : Nat := cursor.getD 0

def ordinaryFloor : List (Option Nat) → Nat
  | [] => 0
  | first :: [] => position first
  | first :: next :: rest => min (position first) (ordinaryFloor (next :: rest))

theorem ordinary_floor_respects_each_consumer (active : List (Option Nat)) (cursor : Option Nat)
    (present : cursor ∈ active) : ordinaryFloor active ≤ position cursor := by
  induction active with
  | nil => simp at present
  | cons head tail ih =>
    cases tail with
    | nil =>
      simp only [List.mem_singleton] at present
      subst cursor
      exact Nat.le_refl _
    | cons next rest =>
      simp only [List.mem_cons, ordinaryFloor] at present ⊢
      rcases present with equal | remaining
      · subst cursor
        exact Nat.min_le_left ..
      · exact Nat.le_trans (Nat.min_le_right ..) (ih (by simpa only [List.mem_cons] using remaining))

theorem no_acknowledgement_prevents_ordinary_pruning (active : List (Option Nat))
    (unacknowledged : none ∈ active) : ordinaryFloor active = 0 := by
  have bound := ordinary_floor_respects_each_consumer active none unacknowledged
  simp [position] at bound
  exact bound

def deletionFloor (active : List (Option Nat)) (forced : Nat) : Nat := max (ordinaryFloor active) forced

/-- Forced pruning may outrun an acknowledgement. Every lost position is
    then far enough above that acknowledgement for the floor check to report a gap. -/
theorem deleted_unobserved_position_implies_gap (active : List (Option Nat)) (forced entry : Nat)
    (cursor : Option Nat) (present : cursor ∈ active) (unobserved : position cursor < entry)
    (removed : entry ≤ deletionFloor active forced) :
    entry ≤ forced ∧ position cursor < deletionFloor active forced := by
  have ordinary := ordinary_floor_respects_each_consumer active cursor present
  have capped : entry ≤ forced := by
    by_cases precedes : forced ≤ ordinaryFloor active
    · rw [deletionFloor, Nat.max_eq_left precedes] at removed
      omega
    · rw [deletionFloor, Nat.max_eq_right (by omega)] at removed
      exact removed
  exact ⟨capped, Nat.lt_of_lt_of_le unobserved (Nat.le_trans capped (Nat.le_max_right ..))⟩

def consumerFrameLength (length : Nat) : Bool := length == 8 || length == 20

theorem valid_cursor_frame_has_full_key (length : Nat) (readable : consumerFrameLength length = true)
    (acknowledged : 8 < length) : length - 8 = 12 := by
  simp only [consumerFrameLength, Bool.or_eq_true, beq_iff_eq] at readable
  omega

example :
    ordinaryFloor [some 20, none] = 0 ∧ ordinaryFloor [some 20] = 20 ∧
      consumerFrameLength 9 = false := by decide

/-- Keys are numbered in native order. A comparison cutoff is supplied by the
existing retention policy after reading that step's acknowledgements and cap. -/
structure RetainedJournal where
  rows : List Nat
  floor : Option Nat

structure RetentionStep where
  committedKey : Nat
  cutoff : Option Nat
  reuseCache : Bool

private def orderedPut (rows : List Nat) (key : Nat) : List Nat :=
  if key ∈ rows then rows else (rows ++ [key]).mergeSort (fun a b => decide (a ≤ b))

private theorem ordered_put_sorted (rows : List Nat) (key : Nat) (sorted : rows.Pairwise (· ≤ ·)) :
    (orderedPut rows key).Pairwise (· ≤ ·) := by
  by_cases present : key ∈ rows
  · simpa [orderedPut, present] using sorted
  · have sorted' := List.pairwise_mergeSort (le := fun a b : Nat => decide (a ≤ b))
      (fun _ _ _ ab bc => decide_eq_true (Nat.le_trans (of_decide_eq_true ab) (of_decide_eq_true bc)))
      (fun a b => by simpa using Nat.le_total a b) (rows ++ [key])
    simpa [orderedPut, present] using sorted'.imp (fun h => of_decide_eq_true h)

private def dequeRows (rows : List Nat) (step : RetentionStep) : List Nat :=
  if step.reuseCache && rows.getLast?.all (fun last => decide (last < step.committedKey)) then
    rows ++ [step.committedKey]
  else orderedPut rows step.committedKey

private theorem deque_rows_eq_put (rows : List Nat) (step : RetentionStep) (sorted : rows.Pairwise (· ≤ ·)) :
    dequeRows rows step = orderedPut rows step.committedKey := by
  unfold dequeRows
  split
  · rename_i hit
    have newer := (Bool.and_eq_true _ _).mp hit |>.2
    have earlier : ∀ a ∈ rows, a < step.committedKey := by
      cases tail : rows.getLast? with
      | none => simp [List.getLast?_eq_none_iff.mp tail]
      | some last =>
        have lastOlder : last < step.committedKey := by simpa [tail] using newer
        obtain ⟨front, shape⟩ := List.getLast?_eq_some_iff.mp tail
        rw [shape] at sorted ⊢
        intro a mem
        rcases List.mem_append.mp mem with frontMem | lastMem
        · exact Nat.lt_of_le_of_lt ((List.pairwise_append.mp sorted).2.2 a frontMem last (by simp)) lastOlder
        · have equal : a = last := by simpa using lastMem
          simpa [equal] using lastOlder
    have fresh : step.committedKey ∉ rows := fun mem => Nat.lt_irrefl _ (earlier _ mem)
    simp only [orderedPut, fresh, ↓reduceIte]
    symm
    apply List.mergeSort_of_pairwise
    exact List.pairwise_append.mpr ⟨sorted.imp (fun h => decide_eq_true h), by simp,
      fun a mem b last => by
        have equal : b = step.committedKey := by simpa using last
        subst b
        exact decide_eq_true (Nat.le_of_lt (earlier a mem))⟩
  · rfl

private def within (cutoff : Option Nat) (key : Nat) : Bool :=
  cutoff.any fun boundary => decide (key ≤ boundary)

private theorem inclusive_prefix (rows : List Nat) (cutoff : Option Nat)
    (sorted : rows.Pairwise (· ≤ ·)) :
    let p := within cutoff
    rows.takeWhile p = rows.filter p ∧
      rows.drop (rows.takeWhile p).length = rows.filter (fun key => !p key) := by
  induction rows with
  | nil => simp
  | cons head tail ih =>
    cases h : within cutoff head with
    | true =>
      have rest := ih sorted.tail
      exact ⟨by simpa [h] using rest.1, by simpa [h] using rest.2⟩
    | false =>
      have outside (key : Nat) (mem : key ∈ tail) : within cutoff key = false := by
        have headLe : head ≤ key := List.rel_of_pairwise_cons sorted mem
        cases cutoff with
        | none => rfl
        | some boundary =>
          have headOutside : boundary < head := by simpa [within] using h
          simpa [within] using Nat.lt_of_lt_of_le headOutside headLe
      have none : tail.filter (within cutoff) = [] :=
        List.filter_eq_nil_iff.mpr (fun key mem => by simp [outside key mem])
      have all : tail.filter (fun key => !within cutoff key) = tail :=
        List.filter_eq_self.mpr (fun key mem => by simp [outside key mem])
      simp [h, none, all]

private def rereadStep (journal : RetainedJournal) (step : RetentionStep) : List Nat × RetainedJournal :=
  let rows := orderedPut journal.rows step.committedKey
  let removed := rows.filter (within step.cutoff)
  let retained := rows.filter (fun key => !within step.cutoff key)
  (removed, ⟨retained, removed.getLast?.or journal.floor⟩)

private def dequeStep (journal : RetainedJournal) (step : RetentionStep) : List Nat × RetainedJournal :=
  let rows := dequeRows journal.rows step
  let removed := rows.takeWhile (within step.cutoff)
  (removed, ⟨rows.drop removed.length, removed.getLast?.or journal.floor⟩)

private theorem deque_step_eq_reread (journal : RetainedJournal) (step : RetentionStep)
    (sorted : journal.rows.Pairwise (· ≤ ·)) : dequeStep journal step = rereadStep journal step := by
  have ordered := ordered_put_sorted journal.rows step.committedKey sorted
  have partition := inclusive_prefix _ step.cutoff ordered
  simp only [dequeStep, rereadStep, deque_rows_eq_put _ _ sorted]
  rw [partition.2, partition.1]

private def trace (run : RetainedJournal → RetentionStep → List Nat × RetainedJournal) :
    List RetentionStep → RetainedJournal → List (List Nat × RetainedJournal)
  | [], _ => []
  | step :: rest, journal =>
    let result := run journal step
    result :: trace run rest result.2

/-- Assume the native fence excludes unmodeled writes and the cache initially
matches the durable window. Each successful prune agrees on the deleted keys,
retained rows and inclusive floor. After a failure, a new trace starts from
the durable rows and may require a fresh read (`reuseCache := false`). -/
theorem cached_retained_prefix_agrees_with_reread (steps : List RetentionStep)
    (initial : RetainedJournal) (sorted : initial.rows.Pairwise (· ≤ ·)) :
    trace dequeStep steps initial = trace rereadStep steps initial := by
  induction steps generalizing initial with
  | nil => rfl
  | cons step rest ih =>
    have kept := (ordered_put_sorted initial.rows step.committedKey sorted).filter
      (fun key => !within step.cutoff key)
    simp only [trace, deque_step_eq_reread initial step sorted, List.cons.injEq, true_and]
    exact ih _ kept

/-- The retention contract keeps the newest `cap` entries still unseen at the
inclusive acknowledgement. The native read counts all keys and acknowledged
keys in one ordered snapshot and requests only the prefix it must remove. -/
theorem counted_prefix_keeps_newest_unacknowledged (rows : List Nat) (ack : Option Nat) (cap : Nat)
    (sorted : rows.Pairwise (· ≤ ·)) :
    let unseen := rows.filter (fun key => !within ack key)
    let kept := unseen.drop (unseen.length - cap)
    let count := max (rows.filter (within ack)).length (rows.length - cap)
    rows.take count ++ kept = rows ∧ rows.length - count = kept.length := by
  have partition := inclusive_prefix rows ack sorted
  have afterAck := partition.2
  rw [partition.1] at afterAck
  have countLe := List.length_filter_le (within ack) rows
  have keepEq : (rows.filter (fun key => !within ack key)).drop
      ((rows.filter (fun key => !within ack key)).length - cap) =
      rows.drop (max (rows.filter (within ack)).length (rows.length - cap)) := by
    rw [← afterAck, List.length_drop, List.drop_drop]
    congr 1
    omega
  dsimp only
  rw [keepEq, List.take_append_drop, List.length_drop]
  exact ⟨rfl, rfl⟩

end Maryk.JournalRetention
