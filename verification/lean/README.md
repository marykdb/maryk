# Maryk data-integrity proofs

This standalone Lean project models data-integrity properties of Maryk. Each
registered proof names a Kotlin function, its assumptions, and regression cases
that exercise the running implementation. Kotlin tests check the correspondence
to those models and exercise the storage and transport behavior the proofs
assume.

Ordered opening vectors check the producer's cache resets and snapshot rows.
Reconnect vectors run decoded frames through the shared Kotlin reducer and
compare the emitted events and completion state after each frame.

## Find a proof

| Folder | Scope |
| --- | --- |
| `Maryk/Replay/` | Catch-up, subscriptions, snapshot handoff, and journals |
| `Maryk/History/` | Retained revisions, deletion lifetimes, and history paging |
| `Maryk/Indexes/` | Index encoding, scan order and bounds, unique claims, and repair |
| `Maryk/Transactions/` | Atomic writes, savepoints, receipts, and revision admission |
| `Maryk/Storage/` | Stored values and qualifiers, schema changes, and format upgrades |
| `Maryk/Recovery/` | Backups, restores, and import/export evidence |
| `Maryk/Values/` | Numeric and timestamp representations, arithmetic, and value dependencies |
| `Maryk/Sql/` | SQL query and mutation semantics |

`Maryk.lean` imports the proof modules. Both `conformance.json` and
`runtime-evidence.json` use full module names such as
`Maryk.Replay.OrderedCatchUp`. Register new modules in all three files.

## Build and check

From `verification/lean`, use the toolchain pinned in `lean-toolchain`:

```sh
lake build --wfail
lake env lean CheckProofAxioms.lean
```

The proof foundation check follows every imported Maryk theorem's dependencies
transitively and allows only `propext`, `Quot.sound`, and `Classical.choice`.

From the repository root, check the contract registry and the linked Kotlin
sources and tests:

```sh
./gradlew :verification:tools:checkLeanConformance
```

To print the Gradle test selectors for JVM, JS and Wasm as JSON:

```sh
./gradlew --quiet :verification:tools:checkLeanConformance --args='--gradle-args'
```

After running the Kotlin tests, verify their Gradle XML reports, including the
same registered IndexedDB selections in both JS and Wasm browsers:

```sh
./gradlew :verification:tools:checkLeanConformance \
  --args='--reports jvmTest --reports jsBrowserTest --reports wasmJsBrowserTest'
```

Pass `--require-webkit` when the IndexedDB suites ran with
`MARYK_INDEXEDDB_WEBKIT=1`. This checks the WebKit results for each linked
case alongside the Chrome and Firefox results.

After a **full** browser run, add `--check-browser-suites` to compare the
classes, method names, execution counts and pass status across browsers in
each of the eight suites. JS and Wasm have separate inventories. CI runs
this check because a truncated report can still contain all proof-linked
tests. For a filtered run, omit this option. An identical omission on every
browser needs an independent check such as the registered test selections.

## Executable ordered replay oracle

Build the Lean modules with `lake build --wfail` in `verification/lean`. Then
run the comparison from the repository root with the pinned `lake` on your
`PATH`.

```sh
./gradlew :store:shared:verifyOrderedReplayOracle --dependency-verification=strict
```

Kotlin generates input traces and sends them as TSV to
`OrderedReplayOracle.lean`. Lean computes the expected steps at test time.
For reconnect traces the comparison checks rejection, emitted frames and
completion after every input frame. For point and scan openings it checks
the emitted events and the client view after every event, including row
positions, lifetimes, revisions and payloads.

To rerun a seed, pass `-PorderedReplayOracleSeed=17`. On a mismatch the task
prints the failing step and its exact TSV input. Save that line with its tabs
intact and pass `-PorderedReplayOracleInput=/absolute/path/to/trace.tsv` to
replay it. The Lean program also reads these files directly from standard
input with `lake env lean --run OrderedReplayOracle.lean`. The Kotlin adapter
represents a key by its last byte, written as a decimal number from 0 to 255.
The default run includes fixed cases on both sides of 127 in addition to the
seeded traces.

The Lean CI job runs this task alongside the fixed vectors. The datastore
conformance tests exercise the snapshot, storage and transport behavior that
supplies inputs to the shared logic.

## Regenerate Kotlin fixtures

Run these commands from `verification/lean` after building. CI compares the
generated outputs byte-for-byte with the checked-in fixtures.

```sh
lake env lean --run VersionRangeVectors.lean > ../../store/shared/src/jvmTest/resources/lean/transaction-version-range.tsv
lake env lean --run OrderedReconnectVectors.lean > ../../store/test/src/commonMain/kotlin/maryk/datastore/test/LeanOrderedReconnectVectors.kt
lake env lean --run OrderedOpeningKernelVectors.lean > ../../store/shared/src/jvmTest/resources/lean/ordered-opening-kernel.tsv
lake env lean --run OrderedReconnectKernelVectors.lean > ../../store/shared/src/jvmTest/resources/lean/ordered-reconnect-kernel.tsv
lake env lean --run AnchoredPaginationVectors.lean > ../../store/test/src/commonMain/kotlin/maryk/datastore/test/LeanAnchoredPaginationVectors.kt
lake env lean --run HistoricMarkerVectors.lean > ../../store/foundationdb/src/commonTest/kotlin/maryk/datastore/foundationdb/LeanHistoricMarkerVectors.kt
```
