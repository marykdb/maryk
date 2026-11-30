import Maryk.Replay.OrderedCatchUp

namespace Maryk.SnapshotHandoff

set_option autoImplicit false

/-- Storage order is supplied by the backend adapter for one consistent snapshot. -/
structure CommitPosition where
  position : Nat
  deriving DecidableEq, Repr

structure Notification (Delta : Type) where
  storageCommit : CommitPosition
  queryRevision : OrderedCatchUp.Revision
  delta : Delta
  deriving DecidableEq, Repr

def afterSnapshot {Delta : Type} (boundary : CommitPosition) (notice : Notification Delta) : Bool :=
  decide (boundary.position < notice.storageCommit.position)

def eligible {Delta : Type} (boundary : CommitPosition) (arrivals : List (Notification Delta)) :
    List (Notification Delta) :=
  arrivals.filter (afterSnapshot boundary)

inductive Delivery (Delta : Type)
  | gap
  | events (notices : List (Notification Delta))
  deriving DecidableEq, Repr

/-- The pending buffer and the active listener apply the same boundary to
    observed events. A signalled journal or buffer gap prevents a successful opening. -/
def handoff {Delta : Type} (boundary : CommitPosition) (gapDetected : Bool)
    (pending late : List (Notification Delta)) : Delivery Delta :=
  if gapDetected then .gap else .events (eligible boundary pending ++ eligible boundary late)

theorem independent_of_activation {Delta : Type} (boundary : CommitPosition)
    (pending late : List (Notification Delta)) :
    handoff boundary false pending late = .events (eligible boundary (pending ++ late)) := by
  simp [handoff, eligible, List.filter_append]

theorem deliver_or_gap {Delta : Type} (boundary : CommitPosition) (gapDetected : Bool)
    (pending late : List (Notification Delta)) (notice : Notification Delta)
    (arrived : notice ∈ pending ++ late) (subsequent : boundary.position < notice.storageCommit.position) :
    handoff boundary gapDetected pending late = .gap ∨
      ∃ delivered, handoff boundary gapDetected pending late = .events delivered ∧ notice ∈ delivered := by
  cases gapDetected
  · right
    refine ⟨eligible boundary (pending ++ late), independent_of_activation boundary pending late, ?_⟩
    simpa [eligible, afterSnapshot, subsequent] using arrived
  · exact Or.inl rfl

theorem covered_not_delivered {Delta : Type} (boundary : CommitPosition) (gapDetected : Bool)
    (pending late delivered : List (Notification Delta)) (notice : Notification Delta)
    (covered : notice.storageCommit.position ≤ boundary.position)
    (opening : handoff boundary gapDetected pending late = .events delivered) :
    notice ∉ delivered := by
  cases gapDetected
  · rw [independent_of_activation] at opening
    cases opening
    simp [eligible, afterSnapshot, Nat.not_lt_of_ge covered]
  · simp [handoff] at opening

def replaceShard {Entry : Type} (queues : Nat → List Entry) (shard : Nat) (tail : List Entry) :
    Nat → List Entry :=
  fun other => if other = shard then tail else queues other

/-- The consumer can visit shards in any order, taking the next retained
    journal entry in each. Entry origin does not affect the dequeue. -/
inductive ShardDrain {Entry : Type} (shardOf : Entry → Nat) :
    (Nat → List Entry) → List Entry → (Nat → List Entry) → Prop where
  | done (queues : Nat → List Entry) : ShardDrain shardOf queues [] queues
  | emit (queues : Nat → List Entry) (entry : Entry) (tail emitted : List Entry)
      (remaining : Nat → List Entry)
      (head : queues (shardOf entry) = entry :: tail)
      (rest : ShardDrain shardOf (replaceShard queues (shardOf entry) tail) emitted remaining) :
      ShardDrain shardOf queues (entry :: emitted) remaining

def onShard {Entry : Type} (shardOf : Entry → Nat) (shard : Nat) (entries : List Entry) :
    List Entry :=
  entries.filter fun entry => decide (shardOf entry = shard)

theorem shard_delivery_is_exact_prefix {Entry : Type} (shardOf : Entry → Nat) (shard : Nat)
    (queued remaining : Nat → List Entry) (emitted : List Entry)
    (drain : ShardDrain shardOf queued emitted remaining) :
    onShard shardOf shard emitted ++ remaining shard = queued shard := by
  induction drain with
  | done queues => rfl
  | emit queues entry tail rest remaining head _ ih =>
    by_cases same : shardOf entry = shard
    · have equation : onShard shardOf shard rest ++ remaining shard = tail := by
        simpa [replaceShard, same] using ih
      have first : entry :: tail = queues shard := by simpa [same] using head.symm
      simpa [onShard, same] using (congrArg (List.cons entry) equation).trans first
    · simpa [onShard, same, Ne.symm same, replaceShard] using ih

/-- A completed shard drain has exactly the committed append sequence for the
    record after the opening snapshot, regardless of origin or other shards. -/
theorem clustered_append_matches_primary {Item : Type}
    (shardOf : Notification Item → Nat) (shard : Nat)
    (belongs : Notification Item → Bool)
    (queued remaining : Nat → List (Notification Item)) (emitted : List (Notification Item))
    (drain : ShardDrain shardOf queued emitted remaining) (completed : remaining shard = [])
    (sameShard : ∀ entry, belongs entry = true → shardOf entry = shard)
    (boundary : CommitPosition) (opening : List Item) :
    opening ++ ((eligible boundary emitted).filter belongs).map (·.delta) =
      opening ++ ((eligible boundary (queued shard)).filter belongs).map (·.delta) := by
  have onRecord (entries : List (Notification Item)) :
      (eligible boundary (onShard shardOf shard entries)).filter belongs =
        (eligible boundary entries).filter belongs := by
    simp only [onShard, eligible, List.filter_filter]
    apply List.filter_congr
    intro entry _
    by_cases matchRecord : belongs entry = true
    · simp [matchRecord, sameShard entry matchRecord]
    · simp [matchRecord]
  have equal := shard_delivery_is_exact_prefix shardOf shard queued remaining emitted drain
  rw [completed, List.append_nil] at equal
  rw [← onRecord emitted, equal]

theorem subsequent_shard_write_delivered_or_gap {Delta : Type}
    (shardOf : Notification Delta → Nat) (shard : Nat)
    (queued remaining : Nat → List (Notification Delta))
    (boundary : CommitPosition) (pending late : List (Notification Delta))
    (drain : ShardDrain shardOf queued (pending ++ late) remaining)
    (completed : remaining shard = []) (gapDetected : Bool) (notice : Notification Delta)
    (committed : notice ∈ queued shard) (subsequent : boundary.position < notice.storageCommit.position) :
    handoff boundary gapDetected pending late = .gap ∨
      ∃ delivered, handoff boundary gapDetected pending late = .events delivered ∧ notice ∈ delivered := by
  have equal := shard_delivery_is_exact_prefix shardOf shard queued remaining (pending ++ late) drain
  rw [completed, List.append_nil] at equal
  have deliveredOnShard : notice ∈ onShard shardOf shard (pending ++ late) := by
    rw [equal]
    exact committed
  exact deliver_or_gap boundary gapDetected pending late notice (List.mem_filter.mp deliveredOnShard).1 subsequent

private def peerAppend : Notification Nat := ⟨⟨11⟩, 7, 2⟩
private def localAppend : Notification Nat := ⟨⟨12⟩, 8, 3⟩

example : [1] ++ (eligible ⟨10⟩ [localAppend, peerAppend]).map (·.delta) ≠
    [1] ++ (eligible ⟨10⟩ [peerAppend, localAppend]).map (·.delta) := by decide

theorem delayed_tail_ignores_source_floor {Delta : Type} (boundary : CommitPosition)
    (retained : List (Notification Delta)) (notice : Notification Delta)
    (member : notice ∈ retained) (later : boundary.position < notice.storageCommit.position) :
    notice ∈ eligible boundary retained := by
  simp [eligible, afterSnapshot, member, later]

example : eligible ⟨10⟩ [peerAppend] = [peerAppend] ∧
    (eligible ⟨10⟩ [peerAppend]).filter (fun notice => decide (8 ≤ notice.queryRevision)) = [] := by
  decide

/-- Only a chronological change stream uses the requested lower revision to
    filter live entries. A materialized view follows every later storage commit. -/
def liveNotices {Delta : Type} (boundary : CommitPosition) (changesOnly : Bool)
    (fromRevision : OrderedCatchUp.Revision) (arrivals : List (Notification Delta)) :
    List (Notification Delta) :=
  if changesOnly then
    (eligible boundary arrivals).filter fun notice => decide (fromRevision ≤ notice.queryRevision)
  else eligible boundary arrivals

theorem future_checkpoint_preserves_live_replay {State Delta : Type}
    (boundary : CommitPosition) (fromRevision : OrderedCatchUp.Revision)
    (opening : State) (apply : State → Delta → State) (arrivals : List (Notification Delta)) :
    (liveNotices boundary false fromRevision arrivals).foldl (fun state notice => apply state notice.delta) opening =
      (eligible boundary arrivals).foldl (fun state notice => apply state notice.delta) opening := by
  simp [liveNotices]

theorem future_checkpoint_keeps_later_notice {Delta : Type}
    (boundary : CommitPosition) (fromRevision : OrderedCatchUp.Revision)
    (pending late : List (Notification Delta)) (notice : Notification Delta)
    (arrived : notice ∈ pending ++ late) (later : boundary.position < notice.storageCommit.position) :
    notice ∈ liveNotices boundary false fromRevision (pending ++ late) := by
  simpa [liveNotices, eligible, afterSnapshot, later] using arrived

theorem chronological_stream_retains_lower_bound {Delta : Type} (boundary : CommitPosition)
    (fromRevision : OrderedCatchUp.Revision) (arrivals : List (Notification Delta))
    (notice : Notification Delta) (below : notice.queryRevision < fromRevision) :
    notice ∉ liveNotices boundary true fromRevision arrivals := by
  simp [liveNotices, Nat.not_le_of_lt below]

/-- A replay that advances the record head commits a visible revision even
    when the primary payload remains unchanged. -/
def revisionOnlyNotice (before committed : OrderedCatchUp.Revision) : Option OrderedCatchUp.Revision :=
  if before < committed then some committed else none

theorem revision_only_replay_matches_primary {Payload : Type}
    (opening : OrderedCatchUp.Row Payload) (committed : OrderedCatchUp.Revision)
    (advances : opening.revision < committed) :
    (revisionOnlyNotice opening.revision committed).elim opening
      (fun revision => { opening with revision }) = { opening with revision := committed } := by
  simp [revisionOnlyNotice, advances]

theorem dropping_revision_only_notice_leaves_a_stale_cache {Payload : Type}
    (opening : OrderedCatchUp.Row Payload) (committed : OrderedCatchUp.Revision)
    (advances : opening.revision < committed) :
    opening ≠ { opening with revision := committed } := by
  intro equal
  exact Nat.ne_of_lt advances (congrArg OrderedCatchUp.Row.revision equal)

private def appendAfterOpening : Notification Nat := ⟨⟨11⟩, 2, 7⟩

example : (liveNotices ⟨10⟩ false 9 [appendAfterOpening]).map (·.delta) = [7] := by decide
example : [0] ++ (liveNotices ⟨10⟩ true 9 [appendAfterOpening]).map (·.delta) ≠
    [0] ++ (liveNotices ⟨10⟩ false 9 [appendAfterOpening]).map (·.delta) := by decide
example : liveNotices ⟨10⟩ true 9 [appendAfterOpening] = [] := by decide

/-- An absent queue is terminal. A successful offer preserves every queued
    notification and adds an eligible notice at the end. -/
def offerMailbox {Delta : Type} (boundary : CommitPosition) (capacity : Nat)
    (state : Option (List (Notification Delta))) (notice : Notification Delta) :
    Option (List (Notification Delta)) :=
  state.bind fun queue =>
    if afterSnapshot boundary notice then
      if queue.length < capacity then some (queue ++ [notice]) else none
    else some queue

theorem covered_notice_preserves_mailbox {Delta : Type} (boundary : CommitPosition)
    (capacity : Nat) (queue : List (Notification Delta)) (notice : Notification Delta)
    (covered : notice.storageCommit.position ≤ boundary.position) :
    offerMailbox boundary capacity (some queue) notice = some queue := by
  simp [offerMailbox, afterSnapshot, Nat.not_lt_of_ge covered]

theorem later_notice_queued_or_mailbox_gap {Delta : Type} (boundary : CommitPosition)
    (capacity : Nat) (queue : List (Notification Delta)) (notice : Notification Delta)
    (later : boundary.position < notice.storageCommit.position) :
    offerMailbox boundary capacity (some queue) notice =
      if queue.length < capacity then some (queue ++ [notice]) else none := by
  simp [offerMailbox, afterSnapshot, later]

theorem mailbox_gap_is_terminal {Delta : Type} (boundary : CommitPosition)
    (capacity : Nat) (notice : Notification Delta) :
    offerMailbox boundary capacity none notice = none := rfl

/-- A durable transaction may publish only an initial segment of its
    notifications before the publication path fails. -/
def committedPublication {Delta : Type} (committed : List Delta) (sent : Nat) :
    List Delta × Bool :=
  (committed.take sent, decide (sent < committed.length))

theorem commit_publication_delivers_or_reports_gap {Delta : Type}
    (committed : List Delta) (sent : Nat) :
    (committedPublication committed sent).1 = committed ∨
    (committedPublication committed sent).2 = true := by
  by_cases complete : committed.length ≤ sent
  · exact Or.inl (List.take_of_length_le complete)
  · exact Or.inr (by simp [committedPublication, Nat.lt_of_not_ge complete])

theorem interrupted_list_appends_require_resnapshot {Item : Type}
    (before committed : List Item) (sent : Nat) (interrupted : sent < committed.length) :
    (committedPublication committed sent).2 = true ∧
      before ++ (committedPublication committed sent).1 ≠ before ++ committed := by
  refine ⟨by simp [committedPublication, interrupted], ?_⟩
  intro equal
  have lengthEqual := congrArg List.length equal
  simp [committedPublication, List.length_take, Nat.min_eq_left (Nat.le_of_lt interrupted)] at lengthEqual
  omega

theorem unpublished_single_write_reports_gap {Delta : Type} (committed : Delta) :
    committedPublication [committed] 0 = ([], true) := rfl

/-- The revision reads bracket both the journal drain and the primary read. -/
structure ReadAttempt where
  before : CommitPosition
  drainedThrough : CommitPosition
  primary : CommitPosition
  after : CommitPosition
  deriving DecidableEq, Repr

def ReadAttempt.ordered (attempt : ReadAttempt) : Prop :=
  attempt.before.position ≤ attempt.drainedThrough.position ∧
    attempt.drainedThrough.position ≤ attempt.primary.position ∧
    attempt.primary.position ≤ attempt.after.position

def firstStableRead {Token : Type} [DecidableEq Token] (token : CommitPosition → Token)
    (budget : Nat) (attempts : List ReadAttempt) : Option ReadAttempt :=
  (attempts.take budget).find? fun a => decide (token a.before = token a.after)

private theorem accepted_read_matches_opening {Token : Type} [DecidableEq Token]
    (token : CommitPosition → Token)
    (noReuse : ∀ first last, token first = token last → first = last)
    (budget : Nat) (attempts : List ReadAttempt) (accepted : ReadAttempt)
    (ordered : accepted.ordered)
    (success : firstStableRead token budget attempts = some accepted) :
    accepted.before = accepted.drainedThrough ∧ accepted.before = accepted.primary := by
  have acceptedToken : decide (token accepted.before = token accepted.after) = true :=
    List.find?_some (p := fun (attempt : ReadAttempt) => decide (token attempt.before = token attempt.after)) success
  have equalTokens := of_decide_eq_true acceptedToken
  have bounds := congrArg CommitPosition.position (noReuse _ _ equalTokens)
  obtain ⟨h₁, h₂, h₃⟩ := ordered
  have drainAtOpen : accepted.before.position = accepted.drainedThrough.position := by omega
  have primaryAtOpen : accepted.before.position = accepted.primary.position := by omega
  exact ⟨congrArg CommitPosition.mk drainAtOpen, congrArg CommitPosition.mk primaryAtOpen⟩

/-- If revision tokens never repeat after a commit, a successful retry accepts
    a journal drain and primary snapshot at the same storage position. -/
theorem accepted_read_agrees {Token : Type} [DecidableEq Token]
    (token : CommitPosition → Token)
    (noReuse : ∀ first last, token first = token last → first = last)
    (budget : Nat) (attempts : List ReadAttempt) (accepted : ReadAttempt)
    (ordered : accepted.ordered)
    (success : firstStableRead token budget attempts = some accepted) :
    accepted.drainedThrough = accepted.primary := by
  obtain ⟨drainAtOpen, primaryAtOpen⟩ :=
    accepted_read_matches_opening token noReuse budget attempts accepted ordered success
  exact drainAtOpen.symm.trans primaryAtOpen

/-- Erasure and replay markers sampled with the accepted opening token describe
    the primary snapshot, when every marker change advances that token atomically. -/
theorem accepted_history_markers_match_primary {Token Markers : Type} [DecidableEq Token]
    (token : CommitPosition → Token) (markers : CommitPosition → Markers)
    (noReuse : ∀ first last, token first = token last → first = last)
    (budget : Nat) (attempts : List ReadAttempt) (accepted : ReadAttempt)
    (ordered : accepted.ordered)
    (success : firstStableRead token budget attempts = some accepted) :
    (firstStableRead token budget attempts).map (fun attempt => markers attempt.before) =
      some (markers accepted.primary) := by
  have primaryAtOpen :=
    (accepted_read_matches_opening token noReuse budget attempts accepted ordered success).2
  simp [success, primaryAtOpen]

private def racedRead : ReadAttempt := ⟨⟨20⟩, ⟨20⟩, ⟨21⟩, ⟨21⟩⟩
private def stableRetry : ReadAttempt := ⟨⟨21⟩, ⟨21⟩, ⟨21⟩, ⟨21⟩⟩

example : firstStableRead CommitPosition.position 3 [racedRead, stableRetry] = some stableRetry := by decide
example : firstStableRead CommitPosition.position 3 [racedRead, racedRead, racedRead] = none := by decide
-- Reused tokens would accept a drain and a primary read from different revisions.
example : firstStableRead (fun _ => 0) 3 [racedRead, stableRetry] = some racedRead := by decide

/-- Journal cursors distinguish events that share a storage commit. -/
structure JournalPosition where
  position : Nat

structure JournalEntry (Delta : Type) where
  key : JournalPosition
  notice : Notification Delta

inductive JournalConsumer (Item : Type)
  | open (cursor : JournalPosition) (view : List Item)
  | requiresSnapshot (cursor : JournalPosition)

/-- An attempted publication can consume a journal row even when the
    notification is interrupted. Only the invalidated stream may skip it. -/
def consumeJournalAppend {Item : Type} (state : JournalConsumer Item)
    (entry : JournalEntry Item) (published : Bool) : JournalConsumer Item :=
  match state with
  | .requiresSnapshot _ => state
  | .open cursor view =>
    if cursor.position < entry.key.position then
      if published then .open entry.key (view ++ [entry.notice.delta])
      else .requiresSnapshot entry.key
    else state

theorem interrupted_publication_invalidates_consumed_cursor {Item : Type}
    (cursor : JournalPosition) (view : List Item) (entry later : JournalEntry Item)
    (unread : cursor.position < entry.key.position) :
    consumeJournalAppend (.open cursor view) entry false = .requiresSnapshot entry.key ∧
      consumeJournalAppend (consumeJournalAppend (.open cursor view) entry false) later true =
        .requiresSnapshot entry.key := by
  simp [consumeJournalAppend, unread]

theorem journal_append_applies_once_at_a_position {Item : Type}
    (cursor : JournalPosition) (view : List Item) (entry : JournalEntry Item)
    (unread : cursor.position < entry.key.position) :
    consumeJournalAppend (consumeJournalAppend (.open cursor view) entry true) entry true =
      .open entry.key (view ++ [entry.notice.delta]) := by
  simp [consumeJournalAppend, unread]

theorem fresh_journal_view_includes_skipped_append {Item : Type}
    (before : List Item) (covered later : JournalEntry Item)
    (subsequent : covered.key.position < later.key.position) :
    let primary := before ++ [covered.notice.delta]
    let fresh := JournalConsumer.open covered.key primary
    consumeJournalAppend (consumeJournalAppend fresh covered true) later true =
      .open later.key (before ++ [covered.notice.delta, later.notice.delta]) := by
  simp [consumeJournalAppend, subsequent, List.append_assoc]

def drainRetained {Delta : Type} (cursor floor : JournalPosition)
    (retained : List (JournalEntry Delta)) : Option (List (JournalEntry Delta)) :=
  if cursor.position < floor.position then none
  else some (retained.filter fun entry => cursor.position < entry.key.position)

/-- A cursor covered by pruning must fail. Otherwise each later commit is
    delivered, provided pruning kept every relevant entry above the floor. -/
theorem retained_delivered_or_gap {Delta : Type} (cursor floor : JournalPosition)
    (retained : List (JournalEntry Delta)) (entry : JournalEntry Delta)
    (kept : floor.position < entry.key.position → entry ∈ retained)
    (subsequent : cursor.position < entry.key.position) :
    drainRetained cursor floor retained = none ∨
      ∃ delivered, drainRetained cursor floor retained = some delivered ∧ entry ∈ delivered := by
  by_cases gap : cursor.position < floor.position
  · exact Or.inl (by simp [drainRetained, gap])
  · right
    have remains := kept (Nat.lt_of_le_of_lt (Nat.le_of_not_gt gap) subsequent)
    refine ⟨retained.filter (fun candidate => cursor.position < candidate.key.position), ?_, ?_⟩
    · simp [drainRetained, gap]
    · simp [remains, subsequent]

/-- Walk the active shards after a retention gap. A shard outside the traversal keeps its old position. -/
def reconciledShardPosition {Shard : Type} [DecidableEq Shard]
    (cursor floor : Shard → JournalPosition) (shard : Shard) : List Shard → Nat
  | [] => (cursor shard).position
  | visited :: rest => if shard = visited then max (cursor shard).position (floor shard).position
      else reconciledShardPosition cursor floor shard rest

theorem recovery_visits_each_active_shard {Shard : Type} [DecidableEq Shard]
    (cursor floor : Shard → JournalPosition) {shard : Shard} {active : List Shard}
    (participates : shard ∈ active) :
    reconciledShardPosition cursor floor shard active = max (cursor shard).position (floor shard).position := by
  induction active with
  | nil => simp at participates
  | cons head tail ih =>
    by_cases here : shard = head
    · simp [reconciledShardPosition, here]
    · have later := (List.mem_cons.mp participates).resolve_left here
      simpa [reconciledShardPosition, here] using ih later

/-- After every active shard has been visited, one new opening can consume the
    exact remaining suffix of each shard, provided its floor does not move again. -/
theorem reconciled_shards_deliver_each_retained_suffix {Shard Delta : Type} [DecidableEq Shard]
    (cursor floor : Shard → JournalPosition) (retained : Shard → List (JournalEntry Delta))
    (active : List Shard) (shard : Shard) (participates : shard ∈ active) :
    let resumed : JournalPosition := ⟨reconciledShardPosition cursor floor shard active⟩
    drainRetained resumed (floor shard) (retained shard) =
      some ((retained shard).filter fun e =>
        (cursor shard).position < e.key.position && (floor shard).position < e.key.position) := by
  dsimp
  rw [recovery_visits_each_active_shard cursor floor participates]
  have covered := Nat.le_max_right (cursor shard).position (floor shard).position
  simp [drainRetained, Nat.not_lt.mpr covered, Nat.max_lt]

/-- The persisted per-region watermark is the maximum of its previous value
    and all keys cleared by this GC batch, even when those keys are sparse. -/
def prunedThrough (previous : Nat) (removed : List Nat) : Nat :=
  removed.foldl max previous

theorem pruning_records_every_removed_key (previous : Nat) (removed : List Nat) :
    previous ≤ prunedThrough previous removed ∧
    ∀ key ∈ removed, key ≤ prunedThrough previous removed := by
  induction removed generalizing previous with
  | nil => simp [prunedThrough]
  | cons key remaining ih =>
    have bounds := ih (max previous key)
    change previous ≤ prunedThrough (max previous key) remaining ∧
      ∀ removedKey ∈ key :: remaining, removedKey ≤ prunedThrough (max previous key) remaining
    refine ⟨Nat.le_trans (Nat.le_max_left ..) bounds.1, ?_⟩
    intro removedKey member
    rcases List.mem_cons.mp member with same | older
    · subst removedKey
      exact Nat.le_trans (Nat.le_max_right ..) bounds.1
    · exact bounds.2 removedKey older

theorem unread_pruning_reports_gap {Delta : Type} (cursor : JournalPosition)
    (previous key : Nat) (removed : List Nat) (retained : List (JournalEntry Delta))
    (unread : cursor.position < key) (wasRemoved : key ∈ removed) :
    drainRetained cursor ⟨prunedThrough previous removed⟩ retained = none := by
  have covered := (pruning_records_every_removed_key previous removed).2 key wasRemoved
  simp [drainRetained, Nat.lt_of_lt_of_le unread covered]

/-- After reporting the gap, a fresh primary snapshot covers the skipped
    prefix when journal keys within the region respect native commit order. -/
theorem resnapshot_covers_skipped_prefix {Delta : Type} (floor event : JournalEntry Delta)
    (snapshot : CommitPosition)
    (ordered : event.key.position ≤ floor.key.position →
      event.notice.storageCommit.position ≤ floor.notice.storageCommit.position)
    (fresh : floor.notice.storageCommit.position ≤ snapshot.position)
    (later : snapshot.position < event.notice.storageCommit.position) :
    floor.key.position < event.key.position := by
  by_cases laterKey : floor.key.position < event.key.position
  · exact laterKey
  · have covered := Nat.le_trans (ordered (Nat.le_of_not_gt laterKey)) fresh
    omega

/-- A recovered consumer can resume behind the restored snapshot. An overtaken
    cursor requires a gap. Otherwise the exact suffix is applied to the primary
    image, including when the retained backlog still contains covered appends. -/
theorem recovered_cursor_appends_exact_suffix_or_gap {Item : Type}
    (cursor : JournalEntry Item) (floor : JournalPosition) (snapshot : CommitPosition)
    (opening : List Item) (covered subsequent : List (JournalEntry Item))
    (cursorCovered : cursor.notice.storageCommit.position ≤ snapshot.position)
    (ordered : ∀ entry ∈ subsequent, entry.key.position ≤ cursor.key.position →
      entry.notice.storageCommit.position ≤ cursor.notice.storageCommit.position)
    (before : ∀ entry ∈ covered, entry.notice.storageCommit.position ≤ snapshot.position)
    (after : ∀ entry ∈ subsequent, snapshot.position < entry.notice.storageCommit.position) :
    (drainRetained cursor.key floor (covered ++ subsequent)).map
      (fun rows => opening ++ (eligible snapshot (rows.map JournalEntry.notice)).map (·.delta)) =
      if cursor.key.position < floor.position then none
      else some (opening ++ subsequent.map (fun entry => entry.notice.delta)) := by
  by_cases gap : cursor.key.position < floor.position
  · simp [drainRetained, gap]
  have unread : (subsequent.filter (fun entry => decide (cursor.key.position < entry.key.position))) = subsequent := by
    apply List.filter_eq_self.mpr
    intro entry found
    exact decide_eq_true (resnapshot_covers_skipped_prefix cursor entry snapshot
      (ordered entry found) cursorCovered (after entry found))
  have skipCovered : eligible snapshot
      ((covered.filter fun entry => decide (cursor.key.position < entry.key.position)).map JournalEntry.notice) = [] := by
    apply List.filter_eq_nil_iff.mpr
    intro notice found
    obtain ⟨entry, member, rfl⟩ := List.mem_map.mp found
    simp [afterSnapshot, Nat.not_lt_of_ge (before entry (List.mem_filter.mp member).1)]
  have keepSubsequent : eligible snapshot (subsequent.map JournalEntry.notice) = subsequent.map JournalEntry.notice := by
    apply List.filter_eq_self.mpr
    intro notice found
    obtain ⟨entry, member, rfl⟩ := List.mem_map.mp found
    simp [afterSnapshot, after entry member]
  simp only [drainRetained, gap, ite_false, Option.map_some, List.filter_append, unread, List.map_append]
  unfold eligible at skipCovered keepSubsequent ⊢
  simp [List.filter_append, skipCovered, keepSubsequent, List.map_map, Function.comp_def]

example :
    let covered : JournalEntry Nat := ⟨⟨4⟩, ⟨⟨12⟩, 90, 2⟩⟩
    let next : JournalEntry Nat := ⟨⟨5⟩, ⟨⟨14⟩, 80, 3⟩⟩
    let drain := drainRetained ⟨3⟩ ⟨3⟩ [covered, next]
    drain.map (fun rows => [1, 2] ++ (eligible ⟨13⟩ (rows.map JournalEntry.notice)).map (·.delta)) = some [1, 2, 3] ∧
      drain.map (fun rows => [1, 2] ++ rows.map (fun entry => entry.notice.delta)) = some [1, 2, 2, 3] := by
  decide

inductive RemoteFrame
  | update (size : Nat)
  | heartbeat
  | gap
  deriving DecidableEq

/-- Flow control occupies reserved lengths outside positive update payloads. -/
def decodeFlowLength (supportsGap : Bool) (length : Int) : Option RemoteFrame :=
  if 0 < length then some (.update length.toNat)
  else if length = 0 then some .heartbeat
  else if supportsGap && length == -1 then some .gap
  else none

theorem gap_frame_is_unambiguous (supportsGap : Bool) (length : Int) :
    decodeFlowLength supportsGap length = some .gap ↔ supportsGap = true ∧ length = -1 := by
  by_cases positive : 0 < length
  · have different : length ≠ -1 := by omega
    simp [decodeFlowLength, positive, different]
  · by_cases zero : length = 0
    · simp [decodeFlowLength, zero]
    · cases supportsGap <;> simp [decodeFlowLength, positive, zero]

theorem gap_frame_preserves_positive_lengths (size : Nat) (positive : 0 < size) (supportsGap : Bool) :
    decodeFlowLength supportsGap size = some (.update size) := by
  simp [decodeFlowLength, Nat.ne_of_gt positive]

inductive ListenerFailure
  | declaredGap
  | mailboxOverflow
  | processing
  deriving DecidableEq

def encodeTerminalGap (supportsGap : Bool) (cause : ListenerFailure) : Option Int :=
  if supportsGap && (cause == .declaredGap || cause == .mailboxOverflow) then some (-1) else none

theorem overflow_crosses_negotiated_transport_as_gap :
    (encodeTerminalGap true .mailboxOverflow).bind (decodeFlowLength true) = some .gap := by
  decide

theorem declared_gap_crosses_negotiated_transport :
    (encodeTerminalGap true .declaredGap).bind (decodeFlowLength true) = some .gap := by
  decide

theorem processing_failure_carries_no_gap_frame (supportsGap : Bool) :
    encodeTerminalGap supportsGap .processing = none := by
  cases supportsGap <;> decide

/-- A native commit version and a local emission sequence have different roles. -/
structure BoundaryEvidence where
  localSequence : Nat
  nativePosition : Option CommitPosition

def includedInSnapshot (event opening : BoundaryEvidence) : Bool :=
  match event.nativePosition, opening.nativePosition with
  | some commit, some snapshot => decide (commit.position ≤ snapshot.position)
  | _, _ => decide (event.localSequence ≤ opening.localSequence)

theorem covered_native_commit_independent_of_arrival (commit snapshot : CommitPosition)
    (emission activation : Nat) (covered : commit.position ≤ snapshot.position) :
    includedInSnapshot ⟨emission, some commit⟩ ⟨activation, some snapshot⟩ = true := by
  simp [includedInSnapshot, covered]

theorem later_native_commit_independent_of_arrival (commit snapshot : CommitPosition)
    (emission activation : Nat) (later : snapshot.position < commit.position) :
    includedInSnapshot ⟨emission, some commit⟩ ⟨activation, some snapshot⟩ = false := by
  simp [includedInSnapshot, Nat.not_le_of_gt later]

-- A delayed tail notification needs its native commit position to be suppressed.
example : includedInSnapshot ⟨52, none⟩ ⟨50, some ⟨21⟩⟩ = false := by decide
example : includedInSnapshot ⟨52, some ⟨20⟩⟩ ⟨50, some ⟨21⟩⟩ = true := by decide

private def alreadyApplied : Notification Nat := ⟨⟨20⟩, 50, 1⟩
private def committedLater : Notification Nat := ⟨⟨21⟩, 49, 2⟩

-- The arrival and query revision are both unreliable proxies for snapshot coverage.
example : handoff ⟨20⟩ false [] [alreadyApplied, committedLater] = .events [committedLater] := by decide
example : [1] ++ ([alreadyApplied, committedLater].map Notification.delta) ≠ [1, 2] := by decide

structure PointOpeningProgress where
  announced : Option Nat
  resetDelivered : Bool
  deliveredRows : Nat

def PointOpeningProgress.complete (opening : PointOpeningProgress) : Bool :=
  opening.resetDelivered && opening.announced == some opening.deliveredRows

def attemptsAfterOpening (previous : Nat) (opening : PointOpeningProgress) : Nat :=
  if opening.complete then 0 else previous

theorem incomplete_point_opening_keeps_retry_count (previous announced delivered : Nat)
    (resetDelivered : Bool) (missingRows : delivered < announced) :
    attemptsAfterOpening previous ⟨some announced, resetDelivered, delivered⟩ = previous := by
  simp [attemptsAfterOpening, PointOpeningProgress.complete, Nat.ne_of_gt missingRows]

theorem point_opening_clears_retry_count_after_last_row (previous rows : Nat) :
    attemptsAfterOpening previous ⟨some rows, true, rows⟩ = 0 := by
  simp [attemptsAfterOpening, PointOpeningProgress.complete]

theorem point_header_alone_keeps_retry_count (previous rows : Nat) :
    attemptsAfterOpening previous ⟨some rows, false, 0⟩ = previous := by
  simp [attemptsAfterOpening, PointOpeningProgress.complete]

def takeReconnectAttempt (limit used : Nat) : Option Nat :=
  if used < limit then some (used + 1) else none

def repeatedlyInterrupted (limit used : Nat) : Nat → Option Nat
  | 0 => some used
  | n + 1 => (repeatedlyInterrupted limit used n).bind (takeReconnectAttempt limit)

theorem incomplete_openings_exhaust_retry_budget (limit used interruptions : Nat)
    (withinBudget : used ≤ limit) :
    repeatedlyInterrupted limit used interruptions =
      if used + interruptions ≤ limit then some (used + interruptions) else none := by
  induction interruptions with
  | zero => simp [repeatedlyInterrupted, withinBudget]
  | succ n ih =>
    rw [repeatedlyInterrupted, ih]
    by_cases within : used + n ≤ limit
    · have room : used + n < limit ↔ used + (n + 1) ≤ limit := by omega
      simp [within, takeReconnectAttempt, room, Nat.add_assoc]
    · have noneNext : ¬ used + (n + 1) ≤ limit := by omega
      simp [within, noneNext]

example : repeatedlyInterrupted 1 0 2 = none := by decide

structure ActiveRegistration where
  id : Nat
  models : List Nat

def retireRegistration (active : List ActiveRegistration) (id : Nat) : List ActiveRegistration :=
  active.filter fun registration => decide (registration.id ≠ id)

def tailEnabled (active : List ActiveRegistration) (model : Nat) : Bool :=
  active.any fun registration => decide (model ∈ registration.models)

/-- Delayed cleanup of a registration already removed by the actor cannot
    change any of the counts used to decide which native journals to read. -/
theorem late_cleanup_preserves_active_registrations (active : List ActiveRegistration) (closed : Nat)
    (retired : ∀ registration ∈ active, registration.id ≠ closed) :
    retireRegistration active closed = active :=
  List.filter_eq_self.mpr fun registration member => decide_eq_true (retired registration member)

theorem close_all_then_activate_stays_eligible (closed : Nat) (successor : ActiveRegistration) (model : Nat)
    (distinct : successor.id ≠ closed) (listens : model ∈ successor.models) :
    tailEnabled (retireRegistration [successor] closed) model = true := by
  simp [retireRegistration, tailEnabled, distinct, listens]

end Maryk.SnapshotHandoff
