# Maryk 0.14.0 compatibility

Use a fresh temporary directory for each candidate snapshot. The build script takes the released source from the local `0.14.0` Git tag and the candidate from the current working tree, including nonignored untracked files. It builds both with their own Gradle dependencies. The probes use separate JVM processes or JavaScript bundles and exchange only persisted data or Remote traffic.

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

- `remote-receipt` drops a commit acknowledgement, replaces the server on the
  same RocksDB store, and checks that the original client recovers the receipt
  without duplicating the revision or incrementing-map allocation.
- `portable-archive` restores an archive from released Memory into candidate
  RocksDB under a different model ID. A fresh process checks values, soft deletes,
  index order, and the next incrementing-map allocation.

The RocksDB and FoundationDB probes also check that version-only opening reports a required migration for a released store with a unique floating-point set, even when the application schema version is unchanged. The FoundationDB probe migrates the clock of the released store during opening and checks that data remains readable after reopening.

The runners keep data and diagnostic files under the supplied temporary directory. The ordinary interruption case uses Unix process signals at a schema publication barrier. Pass `--extended` to the JVM or browser compatibility runner to test a phased schema upgrade on its own released data. The JVM runner first lets the candidate finish storage-format maintenance with the source model, then applies the application schema change. Both an uninterrupted fixture and a fixture killed at Expand, Backfill, Verify, and Contract must pass the same record, history, index, and allocation assertions. Each resumed process checks that it entered the persisted phase and sees the interrupted attempt. A later fresh process checks that opening the published schema does not invoke migration again.

The weekly Build schedule enables the extended cases. The main Build workflow runs both compatibility runners and the FoundationDB
physical recovery drill before its result can be used as release provenance.
The JVM runner reconstructs duplicate-key Remote point responses in both
directions and checks that the first FoundationDB write advances beyond the
legacy clock of a model omitted during upgrade.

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
