# Weights and network size

Almost every threshold in the consensus layer is a fraction of **roster weight**, not of node count. A theory that
reasons in node counts is wrong whenever weights are unequal — which is the Otter default.

## Build the weight table (phase 1)

1. Find the roster: the test's `weightGenerator(...)` / `nodeWeight(...)` call, or `activeRoster.json` in a saved state,
   or the roster in `swirlds.log`. If the test sets nothing, the generator is `WeightGenerators.GAUSSIAN` — average
   weight 1000, standard deviation 100
   (`platform-sdk/consensus-utility/src/testFixtures/java/org/hiero/consensus/test/fixtures/WeightGenerators.java`).
   With a random generator, the weights depend on the seed: read them from the run's output, do not assume them.
2. Write the table:

   ```
   | Node | Weight | % of total |
   Total weight: W
   Super-majority: > 2W/3            (strongly seeing, voting round bumps, fame decisions, tipset snapshot)
   Strong minority: >= W/3          (excessive-branching log; blocks consensus if offline)
   ISS consensus hash: MAJORITY of W (ConsensusHashFinder)
   Fallen-behind trigger: > fallenBehindThreshold × weight of the other nodes (TUN-059, default 0.50)
   ```

3. List the **smallest sets of nodes that make a super-majority**, and the **smallest sets that make a strong
   minority**. These are what theories get checked against.
4. Note zero-weight nodes. They create and gossip events but cannot contribute to a super-majority; the tipset
   algorithm counts their advancement separately (`TipsetAdvancementWeight.zeroWeightAdvancementCount`).

## Check theories against it (phases 1–2)

For any node that is slow, offline, partitioned, behind, or misbehaving in the facts, answer:

- **Can the remaining nodes make a super-majority without it?** If not, consensus advances only as fast as that node,
  and stops while it is offline. Event creation also stops on every node once no new event can advance the tipset
  snapshot (`event-creator.md`, "Behavior during quorum loss") — this shows up as a stall without any error.
- **Can the remaining nodes make a super-majority only with every one of them?** Then the slowest remaining node sets
  how fast rounds reach consensus.
- **Do the affected nodes hold a strong minority?** Then they can stall consensus for everyone; and if they branch,
  the branching assumption (< 1/3 by weight) no longer holds.
- **Does the reporting set exceed the fallen-behind threshold?** By weight, against the *other* nodes' total.

## Network size effects

- **Small networks (≤ 4 nodes)** have little slack: one node is a large fraction of the weight, so one slow or offline
  node changes which super-majorities exist. With 4 equal-weight nodes and one offline, all three remaining nodes are
  needed for every super-majority.
- **A single-node network** reaches super-majority alone; gossip, fallen-behind detection and reconnect never run.
- **Larger networks** raise the load on gossip and intake (more events, more peers per node). If a failure appears
  only above some size, include gossip, intake, and backpressure theories, not just algorithm theories.
- **Unequal weights** mean a small number of heavy nodes can form a super-majority without the light nodes. Consensus
  can then advance without the light nodes' events being ancestors of the judges, so those events can go stale while
  consensus continues normally. Consider this for `haveStaleRatioBetween` failures.

State every conclusion here in the form of [writing.md](writing.md): name the nodes and the weights, then the effect.
