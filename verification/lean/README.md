# Maryk data-integrity proofs

This standalone Lean project models data-integrity properties of Maryk. Each
registered proof names a Kotlin function, its assumptions, and regression cases
that exercise the running implementation. Kotlin tests check the correspondence
to those models and exercise the storage and transport behavior the proofs
assume.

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
python3 scripts/check-conformance.py
```

The checker can print the relevant Gradle test selectors:

```sh
python3 scripts/check-conformance.py --gradle-args
```

After running the Kotlin tests, verify their Gradle XML reports:

```sh
python3 scripts/check-conformance.py --reports jvmTest --reports jsBrowserTest
```

## Regenerate Kotlin fixtures

Run these commands from `verification/lean` after building. CI compares the
generated outputs byte-for-byte with the checked-in fixtures.

```sh
lake env lean --run VersionRangeVectors.lean > ../../store/shared/src/jvmTest/resources/lean/transaction-version-range.tsv
lake env lean --run OrderedReconnectVectors.lean > ../../store/test/src/commonMain/kotlin/maryk/datastore/test/LeanOrderedReconnectVectors.kt
lake env lean --run HistoricMarkerVectors.lean > ../../store/foundationdb/src/commonTest/kotlin/maryk/datastore/foundationdb/LeanHistoricMarkerVectors.kt
```
