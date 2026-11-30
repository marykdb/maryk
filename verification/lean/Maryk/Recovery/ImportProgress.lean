import Std

namespace Maryk.ImportProgress

inductive Observation
  | ready | success | rejected | replyLost
  deriving DecidableEq

structure Progress where
  confirmed : Nat
  rejected : Nat
  unknown : Bool
  deriving DecidableEq

def report (p : Progress) : Observation → Progress
  | .ready => p
  | .success => { p with confirmed := p.confirmed + 1 }
  | .rejected => { p with rejected := p.rejected + 1 }
  | .replyLost => { p with unknown := true }

theorem lost_reply_preserves_confirmed_counts (p : Progress) :
    report p .replyLost = ⟨p.confirmed, p.rejected, true⟩ := rfl

def appendIfAbsent (rows : List Nat) (key : Nat) : List Nat :=
  if key ∈ rows then rows else rows ++ [key]

theorem retry_with_same_key_cannot_insert_a_second_record (rows : List Nat) (key : Nat) :
    appendIfAbsent (appendIfAbsent rows key) key = appendIfAbsent rows key := by
  by_cases present : key ∈ rows <;> simp [appendIfAbsent, present]

-- The store and the caller have different evidence after a lost reply.
def loseReply (rows : List Nat) (key : Nat) (p : Progress) (commit : Bool) :
    List Nat × Progress :=
  (if commit then appendIfAbsent rows key else rows, report p .replyLost)

theorem same_report_can_cover_different_persisted_rows (rows : List Nat) (key : Nat)
    (p : Progress) (fresh : key ∉ rows) :
    (loseReply rows key p true).2 = (loseReply rows key p false).2 ∧
      (loseReply rows key p true).1 ≠ (loseReply rows key p false).1 := by
  refine ⟨rfl, ?_⟩
  change appendIfAbsent rows key ≠ rows
  simp only [appendIfAbsent, ite_eq_right fresh]
  intro equal
  exact fresh (equal ▸ (by simp : key ∈ rows ++ [key]))

/-- An ordinary add reply is positional. Failed rows carry no confirmed key. -/
def boundAddReplies : List Nat → List (Option Nat) → Bool
  | [], [] => true
  | key :: keys, reply :: replies => (reply.getD key == key) && boundAddReplies keys replies
  | _, _ => false

theorem confirmed_reply_names_requested_key (requested : List Nat) (replies : List (Option Nat))
    (position returned : Nat) (bound : boundAddReplies requested replies = true)
    (confirmed : replies[position]? = some (some returned)) :
    requested[position]? = some returned := by
  induction requested generalizing replies position with
  | nil => cases replies <;> simp [boundAddReplies] at *
  | cons key keys next =>
    cases replies with
    | nil => simp [boundAddReplies] at bound
    | cons reply rest =>
      simp [boundAddReplies, Bool.and_eq_true] at bound
      cases position with
      | zero =>
        have head : reply = some returned := by simpa using confirmed
        simpa [head, eq_comm] using bound.1
      | succ position =>
        simpa using next rest position bound.2 (by simpa using confirmed)

example : boundAddReplies [17, 21] [some 21, some 17] = false := by decide

inductive CreationChange where
  | listAppend (values : List Nat)
  | setAdd (values : List Nat)

/-- Set representation is observed through membership. List order and occurrences remain visible. -/
structure Collections where
  ordered : List Nat
  members : List Nat
  deriving DecidableEq

def applyCreationChange (current : Collections) : CreationChange → Collections
  | .listAppend values => { current with ordered := current.ordered ++ values }
  | .setAdd values => { current with members := current.members ++ values }

def listAdditions : CreationChange → List Nat
  | .listAppend values => values
  | .setAdd _ => []

def setAdditions : CreationChange → List Nat
  | .listAppend _ => []
  | .setAdd values => values

/-- After materializing an assignment, subsequent additions in the same creation revision
    preserve the entire list in order and every set member. -/
theorem creation_deltas_preserve_list_prefix_and_set_members (initial : Collections)
    (changes : List CreationChange) (member : Nat) :
    let restored := changes.foldl applyCreationChange initial
    restored.ordered = initial.ordered ++ changes.flatMap listAdditions ∧
      (member ∈ restored.members ↔
        member ∈ initial.members ∨ ∃ change ∈ changes, member ∈ setAdditions change) := by
  induction changes generalizing initial with
  | nil => simp
  | cons change rest ih =>
    cases change <;>
      simp [List.foldl_cons, ih, applyCreationChange, listAdditions, setAdditions,
        List.append_assoc, or_assoc]

-- The old snapshot synthesis dropped the append and replaced the set with the additions.
example : ([CreationChange.listAppend [20, 10], .setAdd [40]].foldl applyCreationChange
    ⟨[10], [30]⟩).ordered = [10, 20, 10] ∧
    30 ∈ ([CreationChange.listAppend [20, 10], .setAdd [40]].foldl applyCreationChange
      ⟨[10], [30]⟩).members ∧ (⟨[10], [40]⟩ : Collections) ≠ ⟨[10, 20, 10], [30, 40]⟩ := by
  decide

inductive ProtoCorpusKind
  | current | history
  deriving DecidableEq

def emptyProtoMarker (kind : ProtoCorpusKind) : List UInt8 :=
  [0, 77, 97, 114, 121, 107, 45, 100, 97, 116, 97, if kind = .history then 2 else 1]

/-- An empty model corpus has an exact marker for its mode and requires multiple-record scope. -/
def acceptsEmptyProto (multiple : Bool) (kind : ProtoCorpusKind) (bytes : List UInt8) : Bool :=
  multiple && decide (bytes = emptyProtoMarker kind)

theorem empty_proto_marker_is_disjoint (multiple : Bool) (kind : ProtoCorpusKind)
    (first : UInt8) (rest : List UInt8) (nonzero : first ≠ 0) :
    acceptsEmptyProto multiple kind (first :: rest) = false := by
  cases kind <;> simp [acceptsEmptyProto, emptyProtoMarker, nonzero]

theorem empty_proto_marker_requires_exact_mode (written read : ProtoCorpusKind) (multiple : Bool) :
    acceptsEmptyProto multiple read (emptyProtoMarker written) = true ↔
      multiple = true ∧ written = read := by
  cases written <;> cases read <;> cases multiple <;> decide

theorem empty_proto_marker_rejects_trailing_bytes (kind : ProtoCorpusKind)
    (rest : List UInt8) (nonempty : rest ≠ []) :
    acceptsEmptyProto true kind (emptyProtoMarker kind ++ rest) = false := by
  simp [acceptsEmptyProto, nonempty]

example (kind : ProtoCorpusKind) : acceptsEmptyProto true kind [] = false := by
  cases kind <;> decide

end Maryk.ImportProgress
