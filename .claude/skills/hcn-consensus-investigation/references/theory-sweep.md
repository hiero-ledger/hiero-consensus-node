# Theory sweep

Phase 2 must consider every row below. For each row, either form a theory that could produce the facts, or decide it
cannot. Only the names of rows that cannot go in the "Ruled out" list; the reasons stay in the ledger in case the user
asks.

A row can yield more than one theory. A theory can span rows (e.g. a reconnect that leaves the event creator holding
an old self-event); file it under the row where the cause starts.

## Production code — one row per architecture topic

| Row | KB home | Typical signatures |
|---|---|---|
| Hashgraph algorithm | `architecture/topics/hashgraph.md`, INV-001–015, RUL-005, SCN-001, SCN-002 | rounds diverge between nodes; ISS where only the running event hash differs; consensus stops while gossip continues |
| Event intake | `event-intake.md`, RUL-004, INV-010, INV-011 | events dropped or held in the orphan buffer; branch logs; duplicate or invalid-event metrics |
| Event creator | `event-creator.md`, SCN-003 | branch (SYM-003); no events created; one node's events going stale |
| Gossip | `gossip.md`, `reasons-not-to-gossip.md` | events not delivered; slow propagation; syncs not starting |
| Health monitor and backpressure | `health-monitor-and-backpressure.md` | creation stops with `OVERLOADED`; permits revoked; queues growing |
| Platform status | `platform-status.md` | SYM-001 (`ACTIVE` → `CHECKING`); a node stuck in a status |
| Restart and PCES | `restart-and-pces.md`, RUL-002, RUL-003 | failure after restart; replay hangs; branch after restart |
| Reconnect | `reconnect.md`, ADR-007 | failure after reconnect; repeated reconnects; stuck in `RECONNECT_COMPLETE` |
| Freeze and upgrade | `freeze-and-upgrade.md`, ADR-002, ADR-006 | rounds after the freeze round; freeze state missing; status not reaching `FREEZE_COMPLETE` |
| Signed state management | `signed-state-management.md`, RUL-001 | missing signatures; use-after-free or reference-count exceptions; leaks |
| ISS detection | `iss-detection.md` | ISS reported when states agree, or not reported when they differ |
| Quiescence | `quiescence.md` | no events while transactions wait; events not breaking quiescence |
| Wiring framework | `wiring-framework.md` | events stuck between components; flush or squelch errors |
| Consensus / Execution boundary | `interfaces/consensus-execution-boundary.md` | pre-handle / consensus / stale counts unbalanced; status not reaching Execution |

Also check `scenarios/` and `heuristics/` for any entry whose `symptoms` match the facts. A matching scenario is a
theory to test, not a conclusion — its mitigation may already be in the code.

## The test harness — always present

| Row | What to check |
|---|---|
| Simulated network | Turtle and Falcon deliver events through `FX/network/simulation/` (`EventRouter`, `ArrivalTimes`, `SimulatedNetworkConnectivity`), rewritten in #28544. Could the simulated delivery order, timing, or echo behaviour produce something production cannot? |
| Simulated gossip outputs | `SimulatedGossip` synthesizes sync progress and fallen-behind / status actions in Turtle. Could those differ from what real gossip would produce? |
| Falcon stubs | Falcon fakes status actions and omits PCES and transactions (`FX/falcon/FalconNode.java`). Does the failing behaviour depend on something stubbed? |
| Test fixtures | Node lifecycle, saved-state loading, the transaction generator, instrumented nodes. |
| The assertion | Is the asserted property actually guaranteed (check it against the invariants and rules)? Is a threshold, timeout or ratio too tight for this network size, weight distribution, or seed? |
| Recent changes | `git log` on the modules involved since the test last passed. Name each change that touches the facts' area as its own theory. |

## The unknown

Always keep "Unknown cause" in the ledger as an open theory (SKILL.md hard rule 2).
