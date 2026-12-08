# Writing

The developers reading these messages think in the KB's terms. A synonym, a skipped step, or a judgment word makes them
stop and reconstruct what was meant — on top of reasoning about an algorithm that is hard already. Clear and concise:
every step present, nothing extra.

## Terminology

Use the term exactly as `glossary.md` defines it. When code uses a deprecated name, give the KB term first and the code
name in a code span: "voting round (`roundCreated`)".

| Do not write | Write |
|---|---|
| fork, forking, equivocation | branch, branching |
| round created, `roundCreated` (alone) | voting round |
| round received, `roundReceived` (alone) | consensus round |
| "round" with no qualifier, where more than one could be meant | birth round / voting round / consensus round / pending consensus round / latest consensus round |
| "generation" with no qualifier | nGen / DeGen / cGen, or sequence number |
| sequence number for `EventImpl.consensusSequence` | consensus sequence (`consensusSequence`) |
| old, aged out, dropped (for events) | ancient / expired / stale — these are distinct |
| stale for "ancient on arrival" | dropped as ancient (stale means admitted, then aged out without reaching consensus) |
| behind, lagging (unqualified) | falling behind (gossip can still catch up) / fallen behind (must reconnect) |
| quorum, majority, 2/3 | super-majority (> 2/3 of roster weight) — or the exact threshold, e.g. `MAJORITY` in ISS detection |
| node count where weight is meant | weight; say "by weight" |
| orphaned event (loosely) | an event in the orphan buffer (its parents are not yet present or ancient) |
| famous witness, for the per-creator merged result | judge |
| state mismatch, hash mismatch | ISS, and its type (`SELF_ISS`, `OTHER_ISS`, `CATASTROPHIC_ISS`) |

If a needed concept has no KB term, define it once in a sentence and use that wording consistently.

## No judgment words

Do not use a word that names an assessment instead of the effect: *decisive, critical, dominates, matters, key, breaks,
problematic, interesting, significant*. Say what changes and through which mechanism.

> **Not:** With 4 equal nodes, a single node offline leaves exactly 3 of 4, just over the super-majority threshold, so
> one slow node becomes decisive.
>
> **But:** With one of 4 equal-weight nodes offline, all three remaining nodes are needed to make a super-majority. So
> the slowest of the three sets how fast rounds reach consensus.

## Mechanism chains

Any causal argument — a theory, an experiment's interpretation, the conclusion — is a numbered list, one step per line,
in the style of the KB's scenario `## Sequence` sections:

```
1. Node 2's orphan buffer is cleared on reconnect; its sequence number counter is not. (observed — DefaultOrphanBuffer#clear)
2. Node 2 receives self-event E5 again via gossip and the orphan buffer assigns it sequence number 812. (observed — F4)
3. ...
```

- Each step states one thing.
- Each step is tagged `(observed)` — seen in an artifact, experiment, or code — or `(reasoned)` — inferred. Cite the
  source: a fact ID, an experiment ID, or a code anchor `module/.../File.java#symbol` (never a line number).
- No step may depend on something not stated in an earlier step or in the facts. If a step needs a "because", the
  because is its own step.
- Name nodes, events, and rounds concretely (node 2, event E5, round 41) rather than "a node" or "some event".

## Paragraphs

Prefer lists and tables. A paragraph longer than three sentences is a smell: split it, or turn it into a chain.

## Self-check before sending

Before every message, check:

1. Any term from the left column of the terminology table?
2. Any judgment word?
3. Any causal step that is not a numbered, tagged line?
4. Any "it", "this" or "that" whose referent is not in the same or previous sentence?
5. Any claim about code without an anchor?

Fix what you find before sending.
