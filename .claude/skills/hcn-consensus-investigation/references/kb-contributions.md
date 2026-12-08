# KB contributions

A finished investigation is the KB's best source of scenarios and heuristics: the heuristics catalog has no entries
yet. Offer a draft after gate 3; write one only when the user asks.

## Before drafting anything

Read, in full:

1. `platform-sdk/docs/consensus-layer/CLAUDE.md` — the authoring guide: non-duplication, anchoring every claim to code,
   stop-and-ask on conflict, freshness markers.
2. `platform-sdk/docs/consensus-layer/LAYOUT.md` — where content belongs; frontmatter and ID conventions.
3. The target catalog's `FORMAT.md` and `README.md`.

Follow them over anything here.

## Which catalog

- **Scenario (`SCN-NNN`)** — this specific incident or edge case: setup, sequence, observable signature, mitigation.
  The investigation's conclusion chain becomes the `## Sequence`, keeping its `(observed)` / `(reasoned)` tags.
  `verification` is `test-reproduced` only if a test reproduces it, `observed` if it was seen in a real run.
- **Heuristic (`HEU-NNN`)** — the reusable pattern: observable symptom → suspected cause → validation. Born
  `unvalidated` unless a real instance (this investigation) confirms it.
- Both cite symptoms by `SYM-NNN`. Reuse an existing one; append a new one to `symptoms.md` only if none fits.
- A property the investigation showed must always hold may be an invariant or rule candidate. Suggest it; do not draft
  it unprompted.

Allocate the ID and add the `README.md` index row in the same change. Set `last_reviewed: TBD`; never set a date by
hand.

## When the KB and the code disagree

If the investigation finds a KB claim that the code contradicts, do not pick one and do not edit the KB silently.
Tell the user: the KB file and claim, the code anchor, and what each says. Note it under "Open items" in the ledger.
The `hcn-consensus-kb-freshness` skill can run a broader drift check if the user wants one.
