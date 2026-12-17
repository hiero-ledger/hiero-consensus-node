# Signed State Snapshot On-Disk Representation

This document describes the exact on-disk layout and binary formats produced by
`SignedStateFileWriterUtils.writeSignedStateToDisk` — the entry point used by the consensus layer
whenever a signed state is persisted for a round (periodic snapshot, freeze state,
state dump). It consolidates every wire-level definition the reader needs,
whether declared in a `.proto` file or in Java via PBJ `FieldDefinition` constants.

---

## 1. Top-level directory

`SignedStateFilePath` computes the round directory as:

```
<savedStateDirectory>/<mainClassName>/<selfId>/<swirldName>/<round>/
```

Example: `data/saved/com.hedera.services.ServicesMain/0/123/4242`.

### 1.1 Atomic write

`WriteStateTask` and `SignedStateFileWriterUtils.writeSignedStateToDisk` build the directory in a
temporary directory:

1. `WriteStateTask#start` creates a fresh temporary directory under `swirlds-tmp/`
   (from `TemporaryFileConfig`), writes the state files there, and creates or requests the
   state snapshot.
2. `WriteStateTask#complete` waits for an async snapshot and copies the PCES files.
3. It then calls `Files.move(tmp, finalRoundDir, ATOMIC_MOVE)`.

`writeSignedStateToDisk` does the same with a synchronous snapshot, through
`FileUtils.executeAndRename`. If the write fails, or a `WriteStateTask` is closed before it
completes, the temporary directory is deleted.

Readers therefore never observe a half-built round directory; if the process is
killed mid-write, the temp directory is orphaned (and cleaned up) without
affecting `saved/…/<round>/`.

### 1.2 Round-directory layout

```
<round>/
├── stateMetadata.txt                ← SavedStateMetadata (human-readable k/v)
├── hashInfo.txt                     ← state-hash mnemonic + info string
├── activeRoster.json               ← active Roster as PBJ JSON
├── consensusSnapshot.json           ← ConsensusSnapshot as PBJ JSON
├── signatureSet.pbj                 ← SigSet (PBJ binary)
├── settingsUsed.txt                 ← effective Configuration dump
├── data/                           ←  State snapshot (see reference below)
└── <pces sub-tree, see §4>
```

See all the details on `data/` in the [State snapshot spec](../../swirlds-state-api/docs/state-snapshot-spec.md).

Data files (`*.pbj`) inside the three sub-directories are **hard-linked** from
the live `swirlds-tmp/…` working directory, never byte-copied. This makes
snapshots cheap and preserves the immutable view even if compaction later
deletes the originating files from the working directory.

---

## 2. Round-directory files

### 2.1 `stateMetadata.txt`

Written by `SavedStateMetadata.write`. It is a plain text file rendered with
`TextTable` (borders disabled), one field per line, **fields emitted in
alphabetical order of the enum name**, format `"<KEY>: <value>"`.

Fields (`SavedStateMetadataField`):

|                Field                 |       Type       |                      Source                      |
|--------------------------------------|------------------|--------------------------------------------------|
| `ROUND`                              | long             | `SignedState.getRound()`                         |
| `HASH`                               | `Hash` (hex)     | `State.getHash()`                                |
| `HASH_MNEMONIC`                      | string           | `Mnemonics.generateMnemonic(hash)`               |
| `NUMBER_OF_CONSENSUS_EVENTS`         | long             | `ConsensusSnapshot.nextConsensusNumber`          |
| `CONSENSUS_TIMESTAMP`                | `Instant`        | `SignedState.getConsensusTimestamp()` or `EPOCH` |
| `LEGACY_RUNNING_EVENT_HASH`          | `Hash` nullable  | `PlatformState.legacy_running_event_hash`        |
| `LEGACY_RUNNING_EVENT_HASH_MNEMONIC` | string nullable  | mnemonic of the above                            |
| `MINIMUM_BIRTH_ROUND_NON_ANCIENT`    | long             | `ancientThresholdOf(state)`                      |
| `SOFTWARE_VERSION`                   | string           | `creationSoftwareVersionOf(state).toString()`    |
| `WALL_CLOCK_TIME`                    | `Instant`        | `Instant.now()` at write time                    |
| `NODE_ID`                            | long             | `selfId.id()` (`Long.MAX_VALUE` if non-node)     |
| `SIGNING_NODES`                      | CSV of longs     | `sigSet.getSigningNodes()`, sorted ascending     |
| `SIGNING_WEIGHT_SUM`                 | long             | `SignedState.getSigningWeight()`                 |
| `TOTAL_WEIGHT`                       | long             | `RosterUtils.computeTotalWeight(activeRoster)`   |
| `FREEZE_STATE`                       | boolean nullable | `SignedState.isFreezeState()`                    |

Compatibility rule (encoded in the class javadoc): new fields must be added as
`@Nullable` / optional. Once all production states have migrated, a field may
be tightened to `@NonNull` / primitive.

### 2.2 `hashInfo.txt`

UTF-8 text, produced via:

```java
writer.write(String.format(PlatformStateUtils.HASH_INFO_TEMPLATE, mnemonic));
```

`mnemonic = Mnemonics.generateMnemonic(state.getHash())`.

The file contains a mnemonic of the virtual map root hash and is provided for
informational purposes only.

### 2.3 `activeRoster.json`

`Roster.JSON.toJSON(roster)` — PBJ’s JSON encoding of the active `Roster`
retrieved via `SignedState.getRoster()`. Schema (`roster.proto`, HAPI):

```proto
message Roster {
  repeated RosterEntry rosterEntries = 1;   // sorted ascending by node_id
}
message RosterEntry {
  uint64 node_id              = 1;
  uint64 weight               = 2;
  bytes  gossip_ca_certificate = 3;         // X.509 DER-encoded
  reserved 4;                               // legacy tls_certificate_hash
  repeated proto.ServiceEndpoint gossip_endpoint = 5;
}

message ServiceEndpoint {
    bytes ipAddressV4 = 1;
    int32 port = 2;
    string domain_name = 3;
}
```

### 2.4 `signatureSet.pbj`

Produced by `SignedState.getSigSet().serialize(WritableStreamingData)`; read
back by `SigSet.deserialize(ReadableStreamingData)`. The payload is plain PBJ
protobuf bytes.

Schema (`platform_state.proto`):

```proto
message SigSet {
  repeated NodeIdSignaturePair nodeIdSignaturePairs = 1;
}
message NodeIdSignaturePair {
  int64 nodeId         = 1;
  int32 signatureType  = 2;   // SignatureType.ordinal() — 0=RSA, 1=ED25519, 2=ECDSA_SECP256K1
  bytes signatureBytes = 3;
}
```

### 2.5 `consensusSnapshot.json`

`ConsensusSnapshot.JSON.toJSON(snapshot)` — PBJ's JSON encoding of the `ConsensusSnapshot`
retrieved via `PlatformStateUtils.consensusSnapshotOf(state)`. Written by
`SignedStateFileWriterUtils.writeConsensusSnapshotFile`.

Purpose: human-readable summary of consensus state at snapshot time, useful for
debugging and for replaying PCES files on top of the hashgraph represented by this state.

Schema (`platform_state.proto`):

```proto
message ConsensusSnapshot {
  uint64 round                                    = 1;
  // field 2 reserved (formerly judge hashes)
  repeated MinimumJudgeInfo minimum_judge_info_list = 3;
  uint64 next_consensus_number                    = 4;
  proto.Timestamp consensus_timestamp             = 5;
  repeated JudgeId judge_ids                      = 6;
}
message MinimumJudgeInfo {
  uint64 round                      = 1;
  uint64 minimum_judge_birth_round  = 2;
}
message JudgeId {
  uint64 creator_id  = 1;
  bytes  judge_hash  = 2;   // SHA-384
}
```

### 2.6 `settingsUsed.txt`

Produced by `PlatformConfigUtils.writeSettingsUsed(directory, configuration)`:
a dump of every effective configuration property resolved for this run. Format
is a human-readable `key=value` listing (not consumed programmatically by the
platform — purely diagnostic).

---

## 3. State data sub-tree: `data/state/`

See all the details in the [State snapshot spec](../../swirlds-state-api/docs/state-snapshot-spec.md).

## 4. PCES files

If `selfId != null`, `SignedStateFileWriterUtils` instantiates a `PcesModule` and
invokes:

```java
pcesModule.copyPcesFilesRetryOnFailure(
        configuration, selfId, directory,
        ancientThresholdOf(signedState.getState()),
        signedState.getRound());
```

This hard-links into the round directory every PCES event file whose content
is still needed to replay state from this snapshot (bounded by the ancient
threshold). File naming follows `PcesFile`:

```
<pcesDir>/<ts>_seq<sequenceNumber>_minBR<min>_maxBR<max>_orig<origin>.pces
```

`SignedStateFileWriterUtils#copyPcesFiles` explicitly notes this step is a temporary
arrangement (#23415); PCES file format is out of scope for this document.

---

## 5. Consolidated protobuf / field reference

All schemas required to parse a signed snapshot, in one place.

**`hapi/hedera-protobuf-java-api/src/main/proto/platform/state/platform_state.proto`**

```proto
message SigSet {
  repeated NodeIdSignaturePair nodeIdSignaturePairs = 1;
}
message NodeIdSignaturePair {
  int64 nodeId         = 1;
  int32 signatureType  = 2;   // 0=RSA, 1=ED25519, 2=ECDSA_SECP256K1
  bytes signatureBytes = 3;
}
```

**`hapi/…/platform/state/platform_state.proto`** — `ConsensusSnapshot` and related types:

```proto
message ConsensusSnapshot {
  uint64 round                                      = 1;
  // field 2 reserved (formerly judge hashes)
  repeated MinimumJudgeInfo minimum_judge_info_list = 3;
  uint64 next_consensus_number                      = 4;
  proto.Timestamp consensus_timestamp               = 5;
  repeated JudgeId judge_ids                        = 6;
}
message MinimumJudgeInfo {
  uint64 round                     = 1;
  uint64 minimum_judge_birth_round = 2;
}
message JudgeId {
  uint64 creator_id = 1;
  bytes  judge_hash = 2;   // SHA-384
}
```

**`hapi/…/services/state/roster/roster.proto`** (summarized):

```proto
message Roster       { repeated RosterEntry rosterEntries = 1; }
message RosterEntry  {
  uint64 node_id                = 1;
  uint64 weight                 = 2;
  bytes  gossip_ca_certificate  = 3;
  repeated proto.ServiceEndpoint gossip_endpoint = 5;
}
```

See more details about proto definition in the [State snapshot spec field reference](../../swirlds-state-api/docs/state-snapshot-spec.md#consolidated-protobuf--field-reference).
