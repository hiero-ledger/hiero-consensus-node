# Environments

Where a failure can be reproduced, and what each environment can and cannot show. Paths below are abbreviated:

- `OT` = `platform-sdk/consensus-otter-tests`
- `FX` = `OT/src/testFixtures/java/org/hiero/otter/fixtures`

The KB deliberately excludes test tooling. `OT/docs/turtle-environment.md` describes Turtle and the simulated network
shared with Falcon; Falcon has no doc beyond javadoc. Re-verify any claim here against the code before relying on it in
a conclusion; this file can drift.

## Matrix

| | Turtle | Falcon | Container | Unit level |
|---|---|---|---|---|
| Nodes | Full platform, all nodes in one JVM, `DeterministicWiringModel` (`FX/turtle/TurtleNode.java`) | Stripped consensus layer: deduplicator, orphan buffer, `DefaultConsensusEngine`, event creator (`FX/falcon/FalconWiring.java`); optional mini nodes with no consensus engine | One Docker container per node, real platform (`consensus-otter-docker-app`) | One `ConsensusImpl` / engine, or a replayed node |
| Time | Simulated, 10 ms ticks | Simulated, 10 ms granularity | Real | Driven by the test |
| Deterministic | Yes, by seed | Yes, by seed per repetition | No | Yes |
| Gossip | **Replaced.** `SimulatedGossip` (`FX/turtle/gossip/`); RPC sync, broadcast and the shadowgraph do not run | Same simulated network as Turtle | Real sockets via Toxiproxy | None |
| Echoes of own events | Yes (`TurtleNetwork` passes `echoes=true`) | No | Real behaviour | n/a |
| Reconnect | No | No | Yes | Snapshot load can be tested |
| PCES, logs, transactions | Yes | No PCES, no transactions, console logs WARN/ERROR only | Yes | As built by the test |
| Metrics CSV | Not seen | No | `data/stats/MainNetStats<N>.csv` | No |
| Speed | Minutes | Very fast; 1000 repetitions by default | Slow | Seconds |

Capabilities each environment declares: `FX/Capability.java`, `FX/turtle/TurtleTestEnvironment.java`,
`FX/falcon/FalconTestEnvironment.java`, `FX/container/ContainerTestEnvironment.java`. A test whose
`@OtterTest(requires=…)` an environment lacks is **disabled** there, not failed.

## Choosing

- **Falcon** is designed for production-like scenarios exercising the event creator and the hashgraph algorithm, and
  runs them very quickly across many seeds. Use it for questions about the consensus algorithm or the tipset
  algorithm, and for failure *rates* (how many seeds out of N fail).
- **Turtle** runs the full platform deterministically. Use it for anything outside gossip and reconnect: intake, PCES,
  restart, freeze, platform status, ISS detection, signed states.
- **Container** is the only environment with real gossip, reconnect, backpressure, and bandwidth limits. Use it when a
  theory depends on those, or on real timing. It is not reproducible; expect to run it several times and compare.
- **Unit level** pins down a suspected `ConsensusImpl` or engine bug once the shape is known:
  - **Replay captured PCES** of the failing nodes into the engine and compare round by round — the strongest
    reproduction for hashgraph bugs, and it works for PCES captured from a Container run. Model:
    `consensus-hashgraph-impl/src/test/.../consensus/MinConsensusRelevantThresholdTest.java` (SCN-002).
  - **Flicker graphs** — hand-written graphs in a text format with trace assertions:
    `consensus-hashgraph-impl/src/testFixtures/.../flicker/`, tests in `src/test/.../consensus/flicker/` (e.g.
    `Scn001Test`, SCN-001).
  - `ConsensusTestOrchestrator` and the event emitters in `consensus-hashgraph-impl/src/testFixtures/`.
  - **The GUI on PCES** — `platform-sdk/consensus-gui/src/test/java/org/hiero/consensus/gui/HashgraphGuiFromPcesMain.java`
    — to step through the actual graph. SCN-001's sequence was confirmed this way.

## Simulated time and timing bugs

Turtle and Falcon run on simulated time and coordinate threads carefully so that runs are deterministic. That makes them
poor at reproducing production timing and race conditions: thread interleavings, queue build-up under real load,
socket-level gossip behaviour, and anything else whose outcome depends on real time.

They can still find such bugs, but only with care. Before proposing Turtle or Falcon for a theory that depends on
timing, either:

1. explain, as a mechanism chain, why the simulated environment can produce the interleaving the theory needs; or
2. state plainly that a clean result there does not weaken the theory.

## Seeds and replay

| Environment | Where the seed is | How to replay |
|---|---|---|
| Turtle | `Random seed: <n>L` on stdout — in the JUnit XML `system-out`, nowhere else | Add `@TurtleSpecs(randomSeed = <n>L)` to the test (source edit; no system property) |
| Falcon | The display name `"<method> <args>[<rep>] seed=<n>L"` and the JUnit report entry `falcon.seed` | `@FalconTest(randomSeed = <n>L)`; run more seeds with `-Dfalcon.repetitions=N` |
| Container | None — not reproducible | Rerun; compare runs |

**Turtle and Falcon are fully deterministic.** Nodes tick in parallel to save time, but a run is still determined by
its seed: nodes do not interact during their tick, and the simulated network drains their submissions single-threaded
in a seeded order (`OT/docs/turtle-environment.md`, "Deterministic Testing"). One run with a pinned seed is enough;
do not rerun to confirm it reproduces.

## Outputs

Per test: `OT/build/<env>/<TestClass>/<method>/` (`FX/util/EnvironmentUtils.java`). Parameterized tests get a `_<millis>`
suffix; a retry renames the previous attempt to `_run1`, `_run2`, ….

- **Turtle, per `node-N/`:** `output/swirlds.log`, `output/swirlds-hashstream/swirlds-hashstream.log`,
  `hgcapp/events_N/*.evts` (event stream), `data/saved/` (signed states, `preconsensus-events/`),
  `settingsUsed.txt`. `node-unknown/` holds log lines with no node id.
- **Container, per node:** `output/swirlds.log`, `swirlds-hashstream.log`, `otter.log`, optional `gc.log`,
  `data/stats/MainNetStats<N>.csv`, `metrics.txt`, `data/saved/` including `preconsensus-events/`.
- **Falcon:** nothing beyond the JUnit XML.
- **JUnit:** `OT/build/test-results/<task>/`, `OT/build/reports/tests/<task>/`.

In CI, `build/turtle` and `build/container` are uploaded only when the step failed **and** network log capture was
enabled; otherwise only JUnit XML exists. If the artifacts needed are missing, say so and propose a local rerun.

Metrics CSVs can be graphed with the `hcn-metrics-csv-graphs` skill. PCES and event-stream files can be inspected with
`pcli` (`platform-sdk/swirlds-cli`: `pces`, `event-stream`, `diagram`, `stats-extract`).

## Commands

```bash
# One Otter test, chosen environment
./gradlew :consensus-otter-tests:testTurtle    --tests "org.hiero.otter.test.HappyPathTest"
./gradlew :consensus-otter-tests:testContainer --tests "org.hiero.otter.test.HappyPathTest"
# Automatic environment selection (what PR CI runs)
./gradlew :consensus-otter-tests:testOtter     --tests "..."
# Falcon, with a repetition override
./gradlew :consensus-otter-tests:testFalcon    --tests "org.hiero.otter.test.falcon.SmokeTest" -Dfalcon.repetitions=200
# Chaos experiments (Container only)
./gradlew :consensus-otter-tests:testChaos     --tests "..."
# Unit level
./gradlew :consensus-hashgraph-impl:test       --tests "..."
```

Tasks are defined in `OT/build.gradle.kts`. Container runs need Docker running.

## Test API pointers

When reading or writing a test: `FX/Network.java` (nodes, weights, topology, partitions, latency, freeze, quiescence),
`FX/Node.java` and `FX/MiniNode.java` (start, kill, saved state, `startSyntheticBottleneck`, `triggerSelfIss`),
`FX/InstrumentedNode.java` (misbehaving node), `FX/assertions/` (entry point `OtterAssertions.assertThat`), and
`FX/chaosbot/` (Container chaos experiments). The test catalog is `OT/src/testOtter/java/org/hiero/otter/test/` and
`OT/src/testFalcon/java/org/hiero/otter/test/falcon/`.
