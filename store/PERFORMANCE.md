# Maryk datastore performance

The default comparison is **0.14 development snapshot (15 November 2026) →
0.15.0-SNAPSHOT (8 December 2026)** through Maryk's typed request API. The
request sweep reran the November workloads on the same host before the final
IndexedDB patch. Follow-up tables identify their own fixtures and builds. The dedicated IndexedDB recovery
comparison uses the published **0.14.0** tag and the patched 0.15 candidate.

The medians describe these runs. Small changes and overlapping run ranges leave
the magnitude uncertain.

## Store configurations

| Store | Measured configuration | Suitable use |
| --- | --- | --- |
| Memory | In-process JVM store; volatile data | Tests, prototypes and application state that fits in memory |
| RocksDB | Embedded JVM store on local SSD with RocksDB 11.14.0, SST format 7, and the macOS ARM64 native comparator | Local persistence without a separate database service |
| FoundationDB | JVM client and local single-process FoundationDB 8.0.1 database with API 800 | Shared server data and distributed transactions; cluster scaling was not measured |
| Remote | Loopback HTTP to a Memory backend in the same JVM; no TLS or SSH | Access to a Maryk service; actual performance depends on its backend and network |
| IndexedDB | Kotlin/JS in Chrome with real IndexedDB | Offline browser records and synchronization |

Persistence and commit guarantees differ. Remote-to-Memory timings do not
represent persistent storage, and local FoundationDB timings do not establish
multi-machine performance.

## Request latency

Times in µs cover complete requests, including validation, indexes, history
and commit behavior. “—” means the workload was not measured.

| Store | Full point read | Full 32-key batch | Projected 20-record timeline | Value-changing update | One-record insert |
| --- | ---: | ---: | ---: | ---: | ---: |
| Memory | 10.0 → 9.0 (−10%) | 26.3 → 27.7 (+5%) | 54.7 → 41.7 (−24%) | 21.3 → 14.3 (−33%) | 13.2 → 12.1 (−8%) |
| RocksDB | 18.4 → 15.8 (−14%) | 170 → 143 (−16%) | 162 → 145 (−10%) | 57.4 → 70.3 (+22%) | 70.9 → 69.3 (−2%) |
| FoundationDB, local | 512 → 480 (−6%) | 1,635 → 1,701 (+4%) | 2,089 → 2,033 (−3%) | 6,431 → 6,051 (−6%) | 5,834 → 5,976 (+2%) |
| Remote → Memory, loopback | 319 → 321 (+1%) | 534 → 571 (+7%) | 452 → 488 (+8%) | 414 → 394 (−5%) | 356 → 322 (−10%) |
| IndexedDB, Chrome | 105 → 110 (+5%) | 655 → 735 (+12%) | 1,331 → 1,529 (+15%) | 1,419 → 1,517 (+7%) | — |

Memory, RocksDB and FoundationDB use the same regular request protocol. Remote
uses fewer requests and connection cooldowns. IndexedDB uses its browser
protocol. See [Variation between runs](#variation-between-runs) for the spread
of point reads, batches and updates.

## Batching

Latency per requested value is the complete batch latency divided by 32.
The derived advantage is `32 × point-read latency / batch latency`, an estimate
against 32 sequential point reads. The table shows both versions of each
derived metric.

| Store | Batch latency per requested value (µs) | Derived batching advantage (×) |
| --- | ---: | ---: |
| Memory | 0.82 → 0.87 | 12.2 → 10.45 |
| RocksDB | 5.30 → 4.48 | 3.5 → 3.52 |
| FoundationDB, local | 51.1 → 53.17 | 10.0 → 9.02 |
| Remote → Memory, loopback | 16.7 → 17.84 | 19.1 → 17.98 |
| IndexedDB, Chrome | 20.5 → 22.97 | 5.1 → 4.79 |

Group useful keys into bounded requests where possible. Byte, transaction and
memory limits still apply.

## Projection

The full-read latencies are in [Request latency](#request-latency). The table
below compares the projected equivalents and JVM allocations per complete
32-key batch. The allocation includes Java heap allocations and excludes
native storage. Within each 0.15 JVM store, a projected batch allocated less
than a full batch. Relative to November, projected batch latency rose in
Memory, FoundationDB, Remote and IndexedDB.

| Store | Projected point (µs) | Projected 32-key batch (µs) | Full batch allocation (KiB) | Projected batch allocation (KiB) |
| --- | ---: | ---: | ---: | ---: |
| Memory | 10.7 → 9.2 (−14%) | 25.0 → 28.4 (+14%) | 26.5 → 20.4 (−23%) | 23.2 → 18.6 (−20%) |
| RocksDB | 18.3 → 15.2 (−17%) | 160 → 158 (−1%) | 170.3 → 170.0 (0%) | 109.5 → 117.3 (+7%) |
| FoundationDB, local | 356 → 441 (+24%) | 1,485 → 1,525 (+3%) | 252.0 → 294.3 (+17%) | 155.1 → 186.8 (+20%) |
| Remote → Memory, loopback | 336 → 301 (−10%) | 479 → 493 (+3%) | 343.7 → 310.3 (−10%) | 232.4 → 222.0 (−4%) |
| IndexedDB, Chrome | 105 → 112 (+7%) | 658 → 753 (+14%) | — | — |

A separate IndexedDB fixture used 1 MiB per record. The narrow indexed
selection of 64 records went from **18.4 to 20.7 ms (+13%)**. The projected
257-key batch went from **61.2 to 67.2 ms (+10%)**. In a separate matched 0.15
Chrome fixture with 150 patients, key-only ascending index pages reduced the
projected 20-record timeline from **1.466 to 1.342 ms (−8%)**.

## Variation between runs

Each cell shows November → December. Ranges are the minimum and maximum of
three independent run summaries. They describe variation across runs.

| Store | Full point read range (µs) | Full 32-key batch range (µs) | Update range (µs) |
| --- | ---: | ---: | ---: |
| Memory | 10.0–10.4 → 8.9–9.1 | 25.1–27.0 → 27.5–28.0 | 17.2–23.2 → 14.1–14.5 |
| RocksDB | 18.2–18.6 → 14.9–15.9 | 169–179 → 141–149 | 56.2–70.3 → 64.9–77.9 |
| FoundationDB, local | 511–514 → 476–483 | 1,629–1,637 → 1,678–1,705 | 6,310–6,515 → 5,842–6,691 |
| Remote → Memory, loopback | 304–352 → 293–324 | 488–670 → 462–745 | 362–484 → 348–472 |
| IndexedDB, Chrome | 104–105 → 109–112 | 628–727 → 722–777 | 1,415–1,693 → 1,441–1,676 |

## History and recovery

A separate history fixture used 100 scalar records with 24 updates each. After
2,000 warm-up calls, requesting the latest 20 deltas plus creation went from
**20.7 to 17.6 µs (−15%)** in Memory and **30.2 to 31.2 µs (+3%)** in RocksDB.

### November development snapshot and December recovery follow-ups

Backup and restore used 100 records with 64 strings and two revisions each.
The target stores were opened before timing. Each run checked restored values
and revisions. Times cover the whole operation for this fixture.

| Store | History backup (ms) | History restore (ms) |
| --- | ---: | ---: |
| Memory | 65.8 → 139.2 (+112%) | 65.7 → 73.6 (+12%) |
| RocksDB | 101.7 → 149.4 (+47%) | 97.5 → 143.5 (+47%) |
| FoundationDB, local | 435.6 → 825.7 (+90%) | 1,337.3 → 1,357 (+1%) |
| Remote → Memory, loopback | 164.3 → 226.2 (+38%) | 157.4 → 199.5 (+27%) |
| IndexedDB, Chrome | 142.2 → 185.1 (+30%) | 636.7 → 720.8 (+13%) |

The December column combines follow-ups from several 0.15 builds. FoundationDB
backup uses the median of three runs after historical reads were batched.
Memory and Remote backups and Memory restore improved over the earlier
December build. RocksDB recovery and Remote restore had overlapping ranges in
those patch comparisons. The IndexedDB values are earlier December measurements,
before the final IndexedDB optimization measured below.

The 0.15 portable backup verifies directory and revision coverage, replays
retained changes against the snapshot boundary, and rechecks the inventory
before publishing. In targeted IndexedDB fixtures, those checks refused
archives with an omitted record, a missing intermediate revision or a source
record erased during export. The published 0.14.0 build completed all three
archives. See [Backup and restore](shared/docs/backup-restore.md) for the
recovery guarantees.

### IndexedDB against published 0.14.0

Chrome 158 ran the build from the 0.14.0 tag and the patched 0.15 candidate
in alternating order. The writer collected the same fixture in memory. All
runs restored and validated both revisions of all 100 records. The four
fresh-fixture profiles per build and the two quiet browser-restart rounds are
separate cohorts. The restart measurement begins after opening the IndexedDB
store, with the OS disk cache active.

| Cohort and operation | Published 0.14.0 → patched 0.15 (ms) |
| --- | ---: |
| Fresh fixture, first backup | 100.6 → 156.9 (+56%) |
| Fresh fixtures, warm backup | 84.8 → 123.8 (+46%) |
| Fresh fixture, first restore | 647.4 → 705.8 (+9%) |
| Fresh fixtures, warm restore | 658.0 → 702.4 (+7%) |
| Browser restart, first backup | 112.2 → 174.6 (+56%) |
| Browser restart, subsequent backups | 85.2 → 126.5 (+48%) |
| Browser restart, first restore | 674.0 → 771.0 (+14%) |
| Browser restart, subsequent restores | 632.0 → 703.0 (+11%) |

Within the fresh-fixture cohort, the patch reduced the 0.15 warm backup from
**138.7 to 123.8 ms** and the first backup from **175.6 to 156.9 ms**. Traced
IndexedDB transactions dropped from **696 to 496**. The patch combined reads
while retaining the backup checks. Restore ranges overlapped between the
unpatched and patched 0.15 builds.

### Archive scaling against published 0.14.0

These are paired runs of the published tag and the patched 0.15 candidate.
RocksDB used a verified native comparator on both versions. All restores
checked the latest values and all acknowledged revision IDs of every record.
The times are medians, with three independent runs or browser profiles per
build for each row.

| Store | Records × revisions per record | Backup 0.14.0 → 0.15 (ms) | Restore 0.14.0 → 0.15 (ms) |
| --- | ---: | ---: | ---: |
| Memory | 1,000 × 2 | 187 → 243 | 114 → 153 |
| Memory | 1,000 × 16 | 110 → 403 | 347 → 420 |
| RocksDB, native | 1,000 × 2 | 322 → 389 | 403 → 527 |
| RocksDB, native | 1,000 × 16 | 319 → 714 | 1,357 → 1,478 |
| IndexedDB, Chrome 158 | 500 × 2 | 427 → 655 | 2,597 → 2,935 |
| IndexedDB, Chrome 158 | 500 × 12 | 560 → 2,491 | 8,327 → 9,282 |

FoundationDB reused a pre-seeded source per build and fixture, with an empty
restore target for each of two paired runs.

| Records × revisions per record | Backup 0.14.0 → 0.15 (s) | Restore 0.14.0 → 0.15 (s) |
| ---: | ---: | ---: |
| 1,000 × 2 | 3.06 → 7.52 | 2.27 → 2.46 |
| 1,000 × 16 | 2.98 → 10.89 | 16.14 → 15.55 |

Records have 64 strings and later revisions change one scalar. At the same
record count, the backup gap grew with retained revisions. One instrumented
FoundationDB 1,000 × 16 run spent about 2.69 s checking coverage and transitions
and 6.43 s reading record histories. Diagnostic timing
of the 500 × 12 IndexedDB archive attributed about 931 ms to coverage and
transition checks and 1,177 ms to reading the record histories. Serializing
and hashing the inventory evidence took about 83 ms. The writer collected the
chunks in memory. Larger archives and external writer I/O are separate
workloads.

In two instrumented 500 × 12 IndexedDB pairs, a foreground update from a
second connection took about 3 ms on 0.14.0 and 944 ms on 0.15. The candidate
holds the writer lock while it checks coverage and transitions. In a separate
paired experiment, an optimistic scan with a final revision check reduced
the update from about 933 to 8 ms, while retries increased backup time from
4.66 to 6.52 s. The measured candidate keeps the writer-lock strategy.
Schedule large portable exports outside latency-sensitive write windows.

### IndexedDB history paging

The November snapshot and both 0.15 builds ran the same fixture and Chrome 158
in four alternating profiles per build. The table compares the November
snapshot with patched 0.15. The fixture used 150 patients, 4,200 clinical
records, 220 dossiers and 128 additional revisions.

| Scenario | Warm p50 (ms) | Warm p95 (ms) | Transactions per query |
| --- | ---: | ---: | ---: |
| Filtered history, projected | 4.15 → 4.65 (+12%) | 5.45 → 5.85 (+7%) | 29 → 31 |
| Unfiltered history, 25 events | 4.40 → 5.05 (+15%) | 5.45 → 6.15 (+13%) | 29 → 29 |
| Descending `ScanChanges` | 17.40 → 17.00 (−2%) | 21.40 → 22.95 (+7%) | 27 → 12 |
| Descending `ScanUpdates` | 17.50 → 16.85 (−4%) | 21.00 → 22.00 (+5%) | 27 → 12 |

The unpatched 0.15 medians were **5.55 ms** for the filtered page and **21.9
and 22.1 ms** for the descending pages. Batching reduced the filtered log
reads from 26 transactions to two and the descending queries from 47 total
transactions to 12, while retaining snapshot and log checks. Descending warm
medians recovered to the November range. Their warm p95 remained higher in this
cohort.

In a separate browser-restart repeat with three samples per scenario per build,
the first unfiltered history page went **15.5 → 18.9 ms (+22%)**.
Descending `ScanChanges` went **35.2 → 38.9 ms (+11%)**, with overlapping
ranges of **33.7–40.7** and **35.6–41.8 ms**. These samples cover the first query
after opening the existing store.

## Additional workload comparisons

### RocksDB and Memory under concurrent load

In the November-to-December saturation runs at eight workers, Memory throughput
went **151,200 → 226,800 ops/s (+50%)** and p99 **156 → 161 µs (+3%)**.
RocksDB throughput went **80,500 → 163,700 ops/s (+103%)** and p99
**327 → 486 µs (+49%)** as more work completed per second.

A separate RocksDB test used the same offered rate for both versions, eight
workers, 90% projected reads and 10% updates, and four JVM runs per build.
Arrival latency includes queue time. The achieved rates matched within each
row.

| Offered ops/s | Mixed p99 from scheduled arrival (µs) | Mixed p99 from request start (µs) |
| --- | ---: | ---: |
| 40,000 | 1,332 → 347 (−74%) | 239 → 194 (−19%) |
| 60,000 | 656 → 484 (−26%) | 222 → 206 (−7%) |
| 75,000 | 1,134 → 498 (−56%) | 233 → 205 (−12%) |

The arrival p99 ranges overlap at 60,000 ops/s. At 75,000 ops/s, the writes-only
p99 from request start went **276 → 297 µs (+8%)**, with overlapping ranges.

### RocksDB indexed writes against published 0.14.0

A separate write-only fixture used eight workers, history enabled and one
secondary index on the field being updated. Each version had a verified native
comparator on macOS ARM64. The releases used RocksDB 11.8.1 and 11.14.0,
respectively, both with SST format 7.

| Offered updates/s | Request p50 0.14.0 → 0.15 (µs) | Request p99 (µs) | p99 from scheduled arrival (µs) |
| ---: | ---: | ---: | ---: |
| 3,000 | 86 → 87 | 211 → 294 | 764 → 813 |
| 7,000 | 58 → 57 | 358 → 233 | 4,717 → 530 |

The large 7,000/s tail on the tagged build had substantial variation across
runs. A separate local offline build of 0.15 lacked the native comparator
resources and showed a much higher indexed-write latency. Check the comparator
at runtime before comparing build performance. The
[publish workflow](../.github/workflows/publish.yml) consumes native
resources tested for the same source revision.

### FoundationDB history and dense reads

These compare November FoundationDB 7.3.81 with an earlier December build
using 8.0.1. The runtimes differ, so the changes include engine and client costs.

| Scenario | November → December latency (ms) |
| --- | ---: |
| Ordinary `GetChanges` | 1.189 → 1.244 (+5%) |
| Dense full read, warm | 3.83 → 3.98 (+4%) |
| Dense projected read, warm | 0.402 → 0.482 (+20%) |
| Dense full read, short run after reopen | 5.13 → 8.00 (+56%) |
| Dense projected read, short run after reopen | 0.468 → 0.704 (+50%) |

The warm dense ranges overlap. The short projected run after reopen had
separate ranges, with a small number of runs. Within the same December
FoundationDB 8.0.1 stack, bounded read-ahead reduced ordinary `GetChanges`
from **2.885 to 1.244 ms** and a separate six-field history projection from
**2.186 to 1.403 ms**.

The release follow-up used 64 dense records and distinguished the first query
in a fresh JVM from a store reopen in the same JVM. With the published engine
stacks, first projected query after reopen went **0.686 → 0.934 ms** across
four pairs. On the same FoundationDB 8.0.1 server with the same Java and
native client, it went **0.86 → 0.84 ms** with overlapping ranges across
three pairs. That control kept the 0.14 code's API selection and bindings.
The first projected query in a new JVM was slower in both comparisons, on
two projected-first samples per build. Opening the store was timed separately.

### Remote loopback with added delay

The main table compares November and December loopback timings. A separate
December JVM comparison adjusted the HTTP client's per-host concurrency on a
local relay that added about 4.1–4.3 ms of delay. At sixteen workers,
throughput went **943 → 2,914 ops/s**, p95 **21.88 → 6.11 ms** and p99
**22.77 → 7.09 ms**. At eight workers, throughput went **990 → 1,528 ops/s**
and p95 **10.55 → 5.73 ms**. Single-worker p95 went **6.26 → 6.84 ms**.
The relay experiment covers the client change on one host. Production networks
were outside its scope.

## Measurement notes

- The main fixture used 500 patients and 14,000 synthetic clinical records
  with history enabled. FoundationDB used atomic seeding. The other JVM stores
  used ordinary requests for seeding.
- The main tables report the median across three runs. For multi-round
  workloads, each run uses the median of the retained round means. The regular
  JVM protocol drops rounds 0–1. Remote and Chrome drop round 0. Timed requests
  include result checks and harness overhead. Percentiles in the follow-up
  tables describe those separate cohorts.
- The host was an Apple M5 MacBook Pro with 10 CPU cores, 24 GiB memory, a local
  SSD and macOS 27.2 to 27.2.1 arm64. JVM runs used OpenJDK 21.0.2 with G1 and a
  64–512 MiB heap. The main browser runs used Chrome 156 in November and Chrome
  158 in December. RocksDB used 11.8.1 and 11.14.0 respectively, with SST format 7.
- The November snapshot is based on `c3a0762af4574c9f1a1b4d97c239dc0532b4bcbc`
  and the December source snapshots on `f9c8028ccde12dac943c1efdff272a1d295fd430`,
  both with local changes. The published 0.14.0 source used for the dedicated
  IndexedDB recovery comparison is
  `f8adb32478f487cb39fe4807db7146a16e5da0a2`.
- The results cover these local fixtures. Distributed scaling, WAN/TLS, crash
  recovery and other platforms require their own measurements.

See [index design](../core/docs/index-design.md) for efficient request patterns.
