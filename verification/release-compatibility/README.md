# Compatibility with released Maryk versions

Use a fresh temporary directory for each candidate snapshot. The build script
checks the selected Git tag against a pinned commit and copies the current
working tree, including nonignored untracked files and excluding tracked
deletions. It refuses to overwrite a prepared snapshot. Each version builds
with its own dependencies. The probes exchange only persisted data or Remote
traffic between separate JVM processes or JavaScript bundles.

The default fixture exercises legacy layouts. The second fixture adds receipt
recovery. Set `receipt_release` to the release identifier of that fixture in
[prepare.sh](prepare.sh). To exercise transaction replay,
use `verification/release-compatibility/prepare.sh "$work" both "$receipt_release"`
in place of the preparation command below. For IndexedDB use
`browser-both "$receipt_release"`. Use the same release argument for both halves when
building the snapshots separately. The browser runner checks the release
and SHA-256 digest of `MARYK_INDEXEDDB_RELEASED_BUNDLE` before using it.
To replace a stale or damaged cache, prepare `browser-both` in a fresh
directory and set the variable to a new file path before running the probe.

```sh
work=$(mktemp -d)
verification/release-compatibility/prepare.sh "$work"
./gradlew :verification:tools:runJvmCompatibility --args="\"$work\""
```

To run specific JVM cases, pass their names after the work path. Use
`./gradlew :verification:tools:runJvmCompatibility --args='--help'` for the list.
The FoundationDB case starts a disposable
cluster on loopback and uses the repository-installed runtime when available.
Override it with `FDB_SERVER`, `FDB_CLI`, and `FDB_LIBRARY_DIR`.

To run the IndexedDB case, install the dependencies in `store/indexeddb/browser-smoke` and provide Chrome through `CHROME_BIN` or Playwright's Chromium installation. The runner starts fresh browser processes with the same disposable profile and same origin.

```sh
verification/release-compatibility/prepare.sh "$work" browser-both
node verification/release-compatibility/BrowserProbe.mjs "$work"
```

The Remote probes check sorted unary and streaming openings, a duplicate-key ordered request, historical reads and a live insertion. The RocksDB and IndexedDB probes seed each engine with the exact released code, then kill the candidate process during a same-format schema upgrade after index rebuild work and before schema publication. A fresh candidate process resumes the upgrade. Another fresh process then verifies the live records and soft-delete metadata, exact retained revision sequence, historical values, order from both old and new indexes at current and historical revisions, and the persisted next allocation after the highest map entry was removed.

- With the receipt fixture the `rocksdb` case also reopens a separate, unchanged schema
  in four JVMs. The release writes a transaction, the candidate replays it and
  writes another. The release replays its own receipt and must report an unknown
  outcome for the compact receipt. The candidate then replays both and checks
  the original keys, committed versions and rows. This tests the rollback limit.
- `remote-receipt` drops a commit acknowledgement, replaces the server on the
  same RocksDB store, and checks that the original client recovers the receipt
  without duplicating the revision or incrementing-map allocation. For a
  receipt-capable server the runner repeats this with a candidate client connected
  before the upgrade to check both generations of capability negotiation.
- `portable-archive` restores an archive from released Memory into candidate
  RocksDB and an explicit v2 export from candidate Memory into released RocksDB.
  Each direction uses a different model ID on restore. A fresh process checks
  values, soft deletes, index order and the next incrementing-map allocation.

RocksDB and FoundationDB check both sides of the unique floating-point set
migration. With the application schema version unchanged, version-only opening
must reject a legacy set that needs migration and reopen a receipt-capable set with both
members intact. FoundationDB also checks that the first write after upgrade
advances beyond the clock of a model omitted during upgrade.

The runners keep data and diagnostic files under the supplied temporary directory. The ordinary interruption case uses Unix process signals at a schema publication barrier. Pass `--extended` to the JVM or browser compatibility runner to test a phased schema upgrade on its own released data. The JVM runner first lets the candidate finish storage-format maintenance with the source model, then applies the application schema change. Both an uninterrupted fixture and a fixture killed at Expand, Backfill, Verify, and Contract must pass the same record, history, index, and allocation assertions. Each resumed process checks that it entered the persisted phase and sees the interrupted attempt. A later fresh process checks that opening the published schema does not invoke migration again.

The main Build workflow runs the legacy JVM and browser checks and the
FoundationDB physical recovery drill. The weekly schedule enables the extended
cases and runs the extended JVM checks against the receipt fixture as well. It also checks
the receipt-capable rolling upgrade, a history cutoff between revisions, and recovery
after a dropped reply, server replacement and restore.

## Combined recovery probes

Build the pinned release and candidate in a fresh work directory.

```sh
work=$(mktemp -d)
verification/release-compatibility/prepare.sh "$work" combined
./gradlew :verification:tools:runCombinedRecovery --args="\"$work\""
```

The runner checks versioned RocksDB export during writes and Remote recovery
after a lost HTTP reply, a truncated subscription, or a process crash. Receipt
cases include physical backups on both sides of the commit, a replacement store,
and a portable restore. Pass case names after the work path to select individual
scenarios. Use `--args='--help'` to list them. Each run keeps its logs alongside
its disposable stores.

Use `verification/release-compatibility/prepare.sh "$work" combined "$receipt_release"`
for the newer release. To exercise
both directions of a rolling upgrade, also run the following cases.

```sh
./gradlew :verification:tools:runCombinedRecovery \
  --args="\"$work\" remote-legacy-receipt remote-released-candidate-restart"
```

- `remote-legacy-receipt` drops a candidate client's commit reply on a released
  server. With the legacy fixture the client must preserve `OutcomeUnknown` without sending
  another write. With the receipt fixture the original binding can recover the same receipt.
  Both cases check the resulting allocation and revision count.
- `remote-released-candidate-restart` keeps a released client open while the
  server is replaced. A receipt-capable client must reset the ordered view, rebuild it
  and apply each subsequent update once. The legacy client can duplicate rows
  in its cache even when the persistent rows and receipt are correct. That
  client's two restart scenarios report `OBSERVED` and log the cache order.
  Upgrade these clients before relying on automatic reconnect. Otherwise
  discard the old view and start a fresh subscription after interruption.

The history probe also removes a final chunk deliberately. Its independent
count of the source records detects that omission. A custom history reader
that returns normally after a valid prefix can leave restore unaware of the
missing suffix. Verify completeness in the reader before returning.
