# Maryk 0.14.0 compatibility

Use a fresh temporary directory for each candidate snapshot. The build script takes the released source from the local `0.14.0` Git tag and the candidate from the current working tree, including nonignored untracked files. It builds both with their own Gradle dependencies. The probes use separate JVM processes or JavaScript bundles and exchange only persisted data or Remote traffic.

```sh
work=$(mktemp -d)
verification/release-compatibility/prepare.sh "$work"
python3 verification/release-compatibility/JvmProbe.py "$work"
```

The JVM runner accepts any subset of `old-client`, `old-server`, `rocksdb`, and `foundationdb` after the work path. The FoundationDB case starts a disposable disk-backed cluster on loopback. It uses the repository-installed server, client and native library when available. Override them with `FDB_SERVER`, `FDB_CLI`, and `FDB_LIBRARY_DIR`.

To run the IndexedDB case, install the dependencies in `store/indexeddb/browser-smoke` and provide Chrome through `CHROME_BIN` or Playwright's Chromium installation. The runner starts fresh browser processes with the same disposable profile and same origin.

```sh
verification/release-compatibility/prepare.sh "$work" browser-both
node verification/release-compatibility/BrowserProbe.mjs "$work"
```

The Remote probes check sorted unary and streaming openings, a duplicate-key ordered request, historical reads and a live insertion. The RocksDB and IndexedDB probes seed each engine with the exact released code, then kill the candidate process during a same-format schema upgrade after index rebuild work and before schema publication. A fresh candidate process resumes the upgrade. Another fresh process then verifies the live records and soft-delete metadata, exact retained revision sequence, historical values, order from both old and new indexes at current and historical revisions, and the persisted next allocation after the highest map entry was removed.

The RocksDB and FoundationDB probes also check that version-only opening reports a required migration for a released store with a unique floating-point set, even when the application schema version is unchanged. The FoundationDB probe migrates the clock of the released store during opening and checks that data remains readable after reopening.

The runners keep data and diagnostic files under the supplied temporary directory. The interruption case uses Unix process signals. It covers a single schema upgrade and interruption point.

The main Build workflow runs both compatibility runners and the FoundationDB
physical recovery drill before its result can be used as release provenance.
The JVM runner reconstructs duplicate-key Remote point responses in both
directions and checks that the first FoundationDB write advances beyond the
legacy clock of a model omitted during upgrade.
