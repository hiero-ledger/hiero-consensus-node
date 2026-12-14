# Hiero Latency Tracer — Data Capture Design

## Problem

The existing e2e latency instrumentation gives aggregate stage timings and quantile histograms, but
nothing that lets us pull up **one specific transaction, event, or round** and see its full timing
journey end to end. Both trackers also allocate a map entry per in-flight transaction
(`ConcurrentSkipListMap`), which is itself overhead we don't want in a purpose-built tracer.

We need a way to record ~20+ timestamped checkpoints per transaction (plus checkpoints for the event
and round it travels in) across ingest → event creation → gossip → consensus → handling → block-item
dispatch, at up to 30K+ TPS, with **zero allocation and negligible overhead when disabled**, so it
can be safely turned on for dedicated 15-minute–2-hour performance test runs and used to investigate
tail-latency outliers and oversized batches after the fact.

## Goals

1. Capture nanosecond-resolution timestamps at defined journey points for every transaction, event, and
   round, on every CN node, plus the two client-side points (create, send) and one client-side receive point.
2. Zero allocation on the recording path; zero measurable overhead when tracing is disabled (JIT-eliminated
   branch).
3. Correlate a transaction to the event it travels in, and an event to the round it travels in, so batch
   size (transactions/event, events/round) can be derived directly from the trace data instead of a
   separate metric.
4. Produce a compact binary file per process (per CN node, and separately on clients) that a later
   post-processing stage (out of scope here) can merge, filter, and visualize.

## Non-Goals (explicitly out of scope for this spec)

- **Any post-processing, filtering, database ingestion, or visualization tooling** (Grafana / Chrome
  Trace Format / Perfetto / OpenTelemetry export). This is a phase-2 spec once real trace data exists.
- **Clients, tests, and benchmarks.** This spec covers the CN side only.
- **Wiring all ~23 instrumentation call sites in this PR.** This spec defines the capture core (module,
  format, ring buffer, ID scheme, config). Wiring each pipeline stage is deliberately left to smaller,
  independently reviewable follow-up PRs, one per pipeline stage.
- **Runtime (hot) toggling.** Enabling/disabling tracing requires a node restart — this is what makes
  the `static final` JIT-elimination guarantee possible, and tracing is only ever used for dedicated perf
  runs that already restart nodes.

## Design

### Module

New module `platform-sdk/swirlds-tracing`, sibling to the existing metrics/config platform-sdk modules.
`hedera-node` and the platform-sdk pipeline modules that need instrumentation points
(`consensus-event-creator-impl`, `consensus-event-intake-impl`, `consensus-gossip-impl`,
`consensus-hashgraph-impl`, `swirlds-platform-core`) take a dependency on it. (Verifying this dependency
edge is cycle-free in the current build graph is an implementation-time check, not a design blocker —
these are all currently downstream of `hedera-node`'s dependents, not upstream of anything tracing would
need to depend on.)

### Record format

One uniform, fixed-size binary record — no per-kind (transaction/event/round) schema branching:

```
selfId:          long (8 bytes)  — meaning depends on `point`'s range (transaction/event/round ID)
parentId:        long (8 bytes)  — 0 except at the two linking points below
point:           byte (1 byte)   — ordinal; ranges distinguish TXN vs EVENT vs ROUND kind
timestampNanos:  long (8 bytes)  — epoch nanoseconds, see Clock strategy
```

25 bytes per record, written as a flat byte layout (not a JVM object's in-memory layout) — no padding
decisions needed since we control serialization directly.

**Hierarchical linkage.** All transactions in one event share the same intake/gossip/consensus
timestamps; all events in one round share the same round-handling timestamps. Rather than recording
those shared timestamps once per contained transaction, they're recorded once at event/round
granularity, and two specific points populate `parentId` to link levels:

- `CN_ASSIGNED_TO_EVENT` (a transaction-kind record): `selfId = txnId`, `parentId = eventId`.
- `EVENT_REACHED_CONSENSUS` (an event-kind record): `selfId = eventId`, `parentId = roundId`.

Every other record leaves `parentId = 0`. This is what lets post-processing derive "transactions per
event" / "events per round" (and thus find the biggest batches) by counting children per parent, with no
separate batch-size metric needed, and it cuts total record volume by roughly the average batch size
(~4 txns/event, ~7.3 events/round) compared to a flat per-transaction-only scheme.

### JFR support

Beside the binary format above, tracing events can be exported as custom JFR events. See config
options below how to enable JFR exporter.

### ID derivation

**Transaction ID** — an FNV-1a hash over already-parsed primitive fields, no protobuf serialization, no
crypto hash, no allocation:

```java
static long transactionTraceId(AccountID payer, Timestamp validStart) {
    long h = 0xcbf29ce484222325L;                 // FNV-1a offset basis
    h = (h ^ payer.accountNum())      * 0x100000001b3L;
    h = (h ^ validStart.seconds())    * 0x100000001b3L;
    h = (h ^ validStart.nanos())      * 0x100000001b3L;
    return h;
}
```

The transaction ID nonce field is not used by Hiero and is deliberately excluded from the hash. Clients
construct the identical `(payer, validStart)` primitives before it ever serializes a `SignedTransaction`,
so it computes the same ID client-side — this is what makes clients' and every CN node's independent trace
files joinable later without a shared wire ID.

**Duplicate transactions are expected, not a collision to avoid.** The same `TransactionID` can
legitimately arrive at more than one node, or twice at the same node; both are rejected as duplicates —
either at ingestion (dedup cache) or at the handle stage. Since duplicates share a `TransactionID`, they
correctly get the *same* trace ID; two `CN_INGEST_ARRIVAL` records for one ID is the expected signature of
a real duplicate submission, not a data bug. This is surfaced explicitly via
`CN_INGEST_REJECTED_DUPLICATE` / `CN_HANDLE_REJECTED_DUPLICATE` terminal points (see Journey points)
rather than the transaction simply appearing to vanish from the trace.

**Event ID** — packed from two fields that are already plain, deterministic, pre-hash reads on
`PlatformEvent`/`EventMetadata`:

```
eventId = (creatorNodeId & 0xFFFF) << 48 | (birthRound & 0xFFFF_FFFF_FFFFL)
```

Deliberately *not* `PlatformEvent`'s `nGen` field — that's non-deterministic and node-local, only
assigned at orphan-buffer release (`DefaultOrphanBuffer`), too late to tag the earlier
event-intake points (hashing, validation, dedup, sig-verify all happen before `nGen` exists).
Assumption to validate once real data exists: a creator produces at most one event per birth round in
normal operation — if that's ever violated, two events would collide onto the same ID. This is a
monitoring item for the post-processing stage, not a code-level guard here.

**Round ID** — `decidedRoundNumber` directly (`ConsensusImpl`), already a globally-unique
monotonic long assigned once per round by consensus. No packing needed.

### Clock strategy

`System.nanoTime()`'s own javadoc (verified against the JDK 25 source,
`java.base/java/lang/System.java`) states: *"The same origin is used by all invocations of this method
in an instance of a Java virtual machine."* The origin is fixed for the JVM's lifetime, so a **single
calibration pair** captured once at startup is sufficient — no background resync thread:

```java
static final long NANO_TIME_0 = System.nanoTime();
static final long EPOCH_NANOS_0 = /* wall-clock epoch nanos read once, paired with the above */;

static long epochNanos() {
    return EPOCH_NANOS_0 + (System.nanoTime() - NANO_TIME_0);
}
```

Every server in the network is PTP-synced, so `epochNanos()` values from different CN nodes and clients
are directly comparable without further adjustment. Residual monotonic-vs-wall-clock rate drift over a
multi-hour run is a documented OS-level effect, not a JDK guarantee — worth a code comment, not an active
mitigation; if drift shows up as a real problem once data exists, that's a follow-up.

### Ring buffer (hand-rolled MPSC, struct-of-arrays)

Producers are ~10-20 threads (ingest gRPC threads, event creation, event-intake stages, gossip, consensus,
transaction handler, dispatch). One dedicated background thread drains and writes. Given the payload is
four primitives, skip a one-object-per-slot Disruptor model in favor of parallel primitive arrays sized to
a power-of-2 capacity, allocated once at startup:

```java
long[] selfIds;             // capacity
long[] parentIds;           // capacity
byte[] points;              // capacity
long[] timestamps;          // capacity
volatile int[] published;   // capacity — per-slot readiness flag
AtomicLong claimCursor;      // producers: getAndIncrement() & mask
long drainedCursor;          // consumer-only, no atomics needed
```

**Producer path**: `claimCursor.getAndIncrement()` → mask to a slot → plain array stores (no volatile
needed on the data itself) → `published[slot] = 1` (the one volatile write that establishes
happens-before for the consumer).

**Consumer**: scans forward from `drainedCursor` while `published[slot] == 1`, batches a run of
contiguous ready slots, writes them in one sequential `FileChannel.write()` call, clears
`published[slot] = 0`, advances `drainedCursor`.

**Backpressure policy**: producers never block — especially not the consensus/handle threads. If the
consumer falls behind and the ring wraps onto an unread slot, that record is overwritten and lost,
counted by a `dropped` counter (exposed as a metric). A capacity in the low millions of slots gives
seconds of headroom at expected record rates; drop-not-block is the safety valve if disk I/O ever stalls.

**Continuous full capture**: the writer thread streams to disk for the entire run duration — no
in-memory-only/triggered-dump mode, no sampling. Retained as a possible future refinement if data volume
becomes a real problem, but not built now.

### Toggle / config

Single source of truth: JVM system property `hiero.tracing` (a string, `OFF`, `BINARY`, or `JFR`).

- `swirlds-tracing` exposes `static final boolean ENABLED = !System.getProperty("hiero.tracing").equals("OFF")`,
  read once at class-init. Every call site is guarded:

  ```java
  if (Tracer.ENABLED) {
      Tracer.transaction(id, Point.CN_INGEST_ARRIVAL);
  }
  ```

  Because `ENABLED` is `static final`, the JIT dead-code-eliminates the entire branch — including argument
  preparation — when false. There is no existing precedent in this codebase for a config-derived
  `static final` flag (checked); this establishes that pattern, deliberately scoped to this one flag.

- A `TracingConfig` `@ConfigData("tracing")` record (mirroring `QuiescenceConfig`'s
  `@ConfigProperty(defaultValue = "false") boolean enabled` pattern exactly) wraps the same system
  property for any DI-time consumers that want it through the normal config API — both read the same
  underlying value, no divergence possible.

### Journey points

Grounded in the actual wiring (`PlatformWiring.java`, `DefaultEventIntakeModule.java`, `ConsensusImpl.java`,
`HandleWorkflow.java`, `BlockStreamManagerImpl.java`). ~23 distinct point values, but the majority fire
at event/round frequency rather than per-transaction, thanks to the hierarchical linkage above.

**Transaction-level** (fires once per real transaction instance — a duplicate gets its own instance):

```
CLIENT_CREATE → CLIENT_SEND → CN_INGEST_ARRIVAL
  → CN_INGEST_ACCEPTED | CN_INGEST_REJECTED_DUPLICATE
  → CN_ASSIGNED_TO_EVENT
  → CN_HANDLE_START | CN_HANDLE_REJECTED_DUPLICATE
  → CN_HANDLE_DISPATCHED
  → CN_BLOCKSTREAM_DISPATCHED
  → CLIENT_DELIVERY_RECEIVED
```

`CN_HANDLE_START` / `CN_HANDLE_DISPATCHED` are supposed to be used in application code when
transaction handling is started and where the per-transaction block item is streamed,
confirmed genuinely per-transaction, not end-of-round batched.

**Event-level** (fires once per event, shared by every transaction it contains):

```
EVENT_CREATED → EVENT_HASHED → EVENT_VALIDATED → EVENT_DEDUPED → EVENT_SIG_VERIFIED
  → EVENT_ORPHAN_RELEASED → EVENT_PCES_WRITTEN
  → EVENT_GOSSIP_SENT | EVENT_GOSSIP_RECEIVED
  → EVENT_REACHED_CONSENSUS
```

Self-created events naturally skip `EVENT_HASHED`/`EVENT_SIG_VERIFIED`; their absence in the trace
is itself the signal distinguishing a self-created event from a peer-relayed one, no separate "origin"
field needed.

**Round-level** (fires once per round):

```
ROUND_FORMED → ROUND_HANDLE_START → ROUND_HANDLE_END
```

### Component boundaries

- `swirlds-tracing` owns: the `Point` enum, the ID-hashing helpers, the ring buffer, the background
  writer, the clock helper, `Tracer.ENABLED`. It has no knowledge of what a transaction,
  event, or round *is* — callers pass primitives (`long selfId`, `long parentId`, `Point point`).
- Each pipeline stage (ingest, event creation, event intake, gossip, consensus, handle, block streaming)
  calls `Tracer.record(...)` at its own existing call site, computing its own ID via the helpers above.
  No new cross-component wiring beyond the one guarded call per site.

## Testing

- **Unit tests** in the new module: ring buffer correctness under concurrent producers (multiple threads
  claiming/publishing, single drain thread reading back exactly what was written, no torn records), ID
  hash determinism (same inputs → same ID, across repeated calls and across a fresh
  `transactionTraceId`/client-side equivalent), clock helper (calibration pair produces monotonic
  `epochNanos()` values matching wall-clock within a tolerance), config wiring
  (`Tracer.ENABLED` reflect the system property correctly), and drop-counter behavior on ring overflow.
- **JIT-elimination sanity check**: a microbenchmark or disassembly check confirming the guarded call
  sites compile away entirely when `hiero.tracing` is OFF — this is the core zero-overhead
  claim and should be verified, not assumed.
- **Compile/format**: `./gradlew :swirlds-tracing:test spotlessApply` for the new module; follow-up PRs
  wiring individual call sites run the existing suites for whatever module they touch (e.g.
  `:test-clients:testEmbedded` — tracing itself is observability-only and shouldn't need new HAPI/BDD coverage).

## Risks / considerations

- **Data volume**: continuous full capture at 30K TPS is expected to run several MB/sec/node even after
  the hierarchical volume reduction; a multi-hour run produces a large file. Accepted for now per the
  "start simple" decision; revisit if disk headroom becomes a real constraint.
- **New `static final`-from-config pattern**: no precedent in this codebase (checked: only
  `JVMPauseDetectorThread.java:15` has a hardcoded, non-config `static final boolean`). Scoped
  deliberately to this one flag rather than generalized.
- **Build graph**: dependency edges from the platform-sdk pipeline modules onto the new
  `swirlds-tracing` module need a cycle check at implementation time (expected to be clean, not verified
  yet).
- **Event ID collision assumption**: "one event per creator per birth round" is believed true in normal
  operation but not enforced; a violation would silently collide two events' trace data. Worth a
  post-processing sanity check once real data exists, not a code-level guard now.

## Rollout

Observability-only, gated entirely behind `hiero.tracing` (default OFF / absent). No behavioral change
to consensus, ingest, or handling when disabled. This spec covers the capture core and module scaffold
only; wiring the ~23 call sites is deliberately split into smaller follow-up PRs, one per pipeline
stage, each independently reviewable and testable.
