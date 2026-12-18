# CLPR Hiero Endpoint Implementation Specification

This document specifies how the CLPR endpoint — the component responsible for peer-to-peer sync orchestration, proof
construction, and transaction submission — is implemented within the Hiero consensus node. Every Hiero consensus node
IS a CLPR endpoint when CLPR is enabled. There is no separate process, sidecar, or external service.

For the cross-platform protocol specification, see the canonical
[CLPR Protocol Specification](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md).
For the architectural rationale and design overview, see the canonical
[CLPR Design Document](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service.md).

---

## Notation

This document uses RFC 2119 keywords per the
[cross-platform spec](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md).
Additional terms:

- "Node" refers to a Hiero consensus node.
- "Endpoint module" refers to the CLPR endpoint code running within a node.
- "CLPR Service" refers to the on-ledger service that manages CLPR state in the Merkle tree.
- "Latest immutable state" refers to the most recent state that has been hashed and signed by consensus (also called
  the latest signed state or latest complete state).

---

# 1. Architecture Overview

## 1.1 Module Placement

The CLPR endpoint is a module within the Hiero consensus node binary. It runs in the same JVM process as the Platform
layer, the application services layer, and the gRPC server infrastructure. It is NOT a separate process, sidecar, or
plugin. It is loaded and initialized as part of the node's standard startup sequence.

```
┌─────────────────────────────────────────────────────────────┐
│                    Hiero Consensus Node                     │
│                                                             │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────────┐  │
│  │   Platform   │  │  App Services│  │   gRPC Server    │  │
│  │  (gossip,    │  │  (Token,     │  │  (HAPI services  │  │
│  │   consensus, │  │   Crypto,    │  │   + CLPR         │  │
│  │   state mgmt)│  │   File, ...) │  │   Endpoint API)  │  │
│  └──────┬───────┘  └──────┬───────┘  └────────┬─────────┘  │
│         │                 │                    │             │
│  ┌──────┴─────────────────┴────────────────────┴─────────┐  │
│  │              CLPR Endpoint Module                      │  │
│  │                                                        │  │
│  │  ┌─────────────┐ ┌──────────────┐ ┌────────────────┐  │  │
│  │  │ Sync        │ │ Proof        │ │ Transaction    │  │  │
│  │  │ Orchestrator│ │ Constructor  │ │ Submitter      │  │  │
│  │  └─────────────┘ └──────────────┘ └────────────────┘  │  │
│  │  ┌─────────────┐ ┌──────────────┐ ┌────────────────┐  │  │
│  │  │ Roster      │ │ gRPC Client  │ │ Peer           │  │  │
│  │  │ Observer    │ │ (outbound)   │ │ Selector       │  │  │
│  │  └─────────────┘ └──────────────┘ └────────────────┘  │  │
│  └────────────────────────────────────────────────────────┘  │
│                                                             │
│  ┌──────────────────────────────────────────────────────────┐│
│  │              Merkle State Tree                           ││
│  │  (CLPR state: channels, queues, endpoints, config)    ││
│  └──────────────────────────────────────────────────────────┘│
└─────────────────────────────────────────────────────────────┘
```

## 1.2 Gradle Modules

The endpoint implementation spans two Gradle modules:

|                Module                 |                                                      Contents                                                      |
|---------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `hiero-clpr-interledger-service`      | API interfaces: `ClprService`, `ClprClient`, store interfaces, `ClprStateProofUtils`                               |
| `hiero-clpr-interledger-service-impl` | Endpoint implementation: handlers, stores, gRPC client/server, sync orchestrator, proof constructor, Dagger wiring |

## 1.3 Dependencies on Existing Node Infrastructure

The endpoint module depends on — but does not modify — the following existing node subsystems:

|              Subsystem               |                           Dependency                            |                                                                    Usage                                                                     |
|--------------------------------------|-----------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| **gRPC Server**                      | Netty-based gRPC infrastructure                                 | Hosts the `ClprEndpointService` alongside existing HAPI services                                                                             |
| **State APIs**                       | `ReadableStates`, `WritableStates`, etc.                        | All CLPR state (channels, queues, endpoints, configuration) is accessed here                                                                 |
| **State Proof Infrastructure**       | `StateProofBuilder`, `MerklePathBuilder`, block proofs          | Constructs proofs over CLPR state for outbound syncs                                                                                         |
| **Transaction Submission**           | `SubmissionManager`                                             | Submits node-signed `submitBundle` transactions directly for consensus (bypasses `IngestWorkflow`, which is for external client submissions) |
| **Roster Management**                | `RosterService`, active roster state                            | Reads the consensus roster to derive the CLPR endpoint set                                                                                   |
| **TSS (Threshold Signature Scheme)** | TSS signing infrastructure                                      | Provides aggregate signatures over state roots for proof construction                                                                        |
| **Dagger DI**                        | `HederaInjectionComponent`, component lifecycle                 | Manages endpoint module startup, shutdown, and threading                                                                                     |
| **Configuration**                    | `ConfigProvider`, `ClprConfig` record                           | Runtime configuration for all endpoint parameters                                                                                            |
| **Metrics**                          | `Metrics` infrastructure                                        | Exposes endpoint-specific counters, gauges, and histograms                                                                                   |
| **Node Identity**                    | Node's TLS certificate, ECDSA secp256k1 signing key, account ID | Used for the endpoint's TLS listener (confidentiality only, not authentication) and payload signing via ECDSA secp256k1 key                  |

## 1.4 Dagger Integration

The endpoint module is wired into the node's Dagger dependency injection graph via
`HederaStateInjectionModule`. Key injectable components:

- `ClprChannelManager` — manages the lifecycle of peer channels and sync scheduling
- `ClprEndpointClient` — the outbound gRPC client for contacting peer endpoints
- `ClprStateProofManager` — constructs state proofs from the Merkle tree
- `AppContext` — provides access to node identity, configuration, and platform state

---

# 2. gRPC Server Integration

## 2.1 Service Registration

The `ClprEndpointService` gRPC service is registered alongside existing HAPI services on the node's Netty gRPC
server during node initialization. It follows the same registration pattern as `CryptoServiceDefinition`,
`TokenServiceDefinition`, and other HAPI service definitions.

```protobuf
service ClprEndpointService {
  rpc sync(ClprSyncPayload) returns (ClprSyncPayload);
}
```

The service definition class (`ClprEndpointServiceDefinition`) implements `RpcServiceDefinition` and declares the
`sync` RPC method. It is discovered and registered by the same `ServiceRegistration` mechanism that handles all
other HAPI services.

**Dynamic enable/disable.** The `ClprEndpointService` is always registered, regardless of the `clprEnabled` flag.
The flag is checked dynamically at call time — when CLPR is disabled, calls return `UNAVAILABLE`. This ensures the
governing council can enable or disable CLPR via a configuration update without requiring node restarts, providing
a runtime kill-switch for emergency situations.

## 2.2 Port Configuration

The `ClprEndpointService` shares the node's existing gRPC port (default 50211 for non-TLS, 50212 for TLS).
A dedicated port is NOT required for the initial implementation.

**Rationale.** Sharing the port simplifies deployment and firewall configuration. The CLPR endpoint protocol is
a single unary RPC — it does not require streaming or long-lived connections. The existing gRPC server's thread pool
and connection limits are sufficient for the expected sync frequency.

**Future consideration.** If CLPR sync traffic grows to a level where it contends with HAPI query/transaction
traffic, a dedicated port (`clpr.endpointPort`) MAY be introduced. This would require configuring a second Netty
gRPC server instance within the same node process.

## 2.3 TLS Configuration

All CLPR endpoint-to-endpoint communication MUST use TLS. The node's existing TLS configuration is reused:

- **Server TLS.** The node's HAPI TLS certificate (DER-encoded) is used as the server certificate. This is the
  same certificate advertised in the node's `ClprEndpoint.tls_certificate` field, which the network does not use.
- **Client TLS.** Outbound gRPC connections to peer endpoints use ordinary TLS without a client certificate. The
  client does not validate the server certificate or hostname.
- **Peer verification.** TLS provides transport encryption. Peer identity verification is NOT based on TLS
  certificate matching against an on-chain roster — peer endpoint data is not stored in state. Instead,
  authentication is proof-based: any peer that provides a valid bundle proof (verified by the Channel's
  verifier contract) is legitimate regardless of identity. Local shunning of endpoints that send invalid data is
  optional and gated by `clpr.syncPeerExclusionEnabled`.

**TLS mode.** Standard TLS (server-side certificate) is sufficient. Mutual TLS is NOT required since peer
authentication does not rely on certificate matching against a roster.

**Triple-key architecture.** Per cross-platform spec §1.2, endpoints have separate TLS and ECDSA signing keys. On
Hiero, nodes use three distinct keys:

1. **TLS key** (from the node's HAPI TLS certificate) — TLS transport encryption only. Reuses the node's existing
   HAPI TLS certificate; no additional TLS key provisioning is required.
2. **ECDSA secp256k1 key** — `endpoint_signature` and local misbehavior detection (see spec §1.5). MAY be the node's
   existing ECDSA secp256k1 key if available, or a dedicated key generated for CLPR operations.
3. **Ed25519/ECDSA key** (on the node's account) — signs HAPI transactions (`submitBundle`, etc.) submitted to the
   local ingest pipeline. Never exposed in the CLPR protocol wire format.

Account key changes (e.g., rotating the node account's Ed25519 key) do NOT affect the CLPR protocol — only the
`ecdsa_signing_key` matters for endpoint identity. `tls_certificate` and `account_id` are not used by the network.

## 2.4 gRPC Message Size

Both directions of the Hiero gRPC stream accept serialized `ClprStreamingSyncPayload` frames
up to 4 MiB. The ledger's advertised `max_sync_bytes` bounds delivery within that transport
capacity. Hiero senders reserve 114 bytes from the peer's wire limit for framing. They also reserve
2 KiB from the smaller of 128 KiB and the local consensus calldata limit for verifier arguments.
The default proof limit is 126 KiB. Larger backlogs drain over successive exchanges.
Peers with a legacy advertisement above 4 MiB must keep each frame within transport capacity.

---

# 3. Sync Orchestration

## 3.1 Sync Loop

Each node runs a **sync orchestrator** that initiates outbound sync calls to peer endpoints **only when there are
pending outbound messages**. Inbound messages are received passively — the remote peer dials this node when it has
messages to deliver. The orchestrator runs on a dedicated thread pool managed by the Dagger DI framework.

**Outbound sync trigger.** The orchestrator monitors each active Channel's queue state. When a Channel has
pending outbound messages (i.e., `next_message_id > acked_message_id`), the orchestrator initiates a sync to a
peer endpoint. No outbound syncs are initiated when there is nothing to send.

**Sync interval computation.** The outbound sync interval for a Channel is derived from the peer ledger's
`max_syncs_per_sec` configuration and the number of local endpoints registered on that Channel:

```
sync_interval_ms = 1000 * num_local_endpoints / max_syncs_per_sec
```

For example, if the peer advertises `max_syncs_per_sec = 10` and there are 25 local endpoints, each endpoint
syncs at most once every 2500 ms. This ensures the aggregate sync rate across all local endpoints stays within
the peer's advertised limit.

If `max_syncs_per_sec` is not yet known (e.g., the Channel is newly registered and no `ConfigUpdate` has been
received), the endpoint uses a conservative default of 1 sync per second per endpoint until the peer's
configuration is received.

**Inbound sync handling.** This node receives inbound sync calls from peer endpoints at any time. No polling or
heartbeat syncing is needed to receive messages — the peer initiates the sync when it has outbound messages for
this ledger. The endpoint module tracks inbound sync frequency per `(channel_id, remote_endpoint_account_id)`
pair to detect abuse (see Section 12.1).

**Channel status filtering.** Per cross-platform spec §2.1.1, ACTIVE, PAUSED, CLOSING, and DRAINED Channels all
participate in syncs (both inbound and outbound). PAUSED Channels continue outbound syncs and accept inbound
syncs, but reject inbound bundles containing out-of-order responses. CLOSING and DRAINED Channels continue
syncing to drain queues. PENDING Channels do not sync. CLOSED Channels cease normal syncs but retain the
final close-notification obligation described in Section 13.4, which Hiero does not yet implement
([#28315](https://github.com/hiero-ledger/hiero-consensus-node/issues/28315)).

## 3.2 Peer Endpoint Selection

When initiating a sync for a Channel, the endpoint must select a peer endpoint from the Channel's peer roster.

**Selection algorithm:**

1. **Filter.** Defer endpoints until their next retry time. When `clpr.syncPeerExclusionEnabled=true`, also
   remove endpoints whose circuit breaker is open (see Section 13).
2. **Randomize.** From the remaining candidates, select one using weighted random selection.
3. **Weight factors:**
   - **Base weight:** Equal for all candidates (ensures randomization).
   - **Reputation bonus:** Endpoints that have completed successful syncs recently receive a higher weight.
   - **Reputation penalty:** Endpoints that have recently failed or timed out receive a lower weight.
   - **Recency penalty:** If this node synced with a specific peer endpoint on the last tick, that endpoint's
     weight is reduced (prevents persistent pairing, which is a Sybil attack vector per the design doc Section 3.1.2).

**Reputation tracking.** Each node maintains a local, ephemeral reputation table keyed by
`(channel_id, peer_endpoint_account_id)`. This table is not persisted to state — it is rebuilt from scratch
on node restart. Entries decay over time (exponential decay with a half-life of `clpr.reputationDecaySeconds`,
default: 300 seconds).

**Outbound destinations.** The canonical CLPR protocol requires numeric IPv4 or IPv6 addresses. DNS hostnames
are a Hiero-local extension for test networks such as Solo. Every channel receives the publishing ledger's
manifest, so all peers that need to dial a published hostname must support the extension.

Set the node-local `clpr.allowDnsPeerEndpoints=true` on each dialing node. It can continue publishing numeric
addresses on its own ledger. DNS resolution and the gRPC stream share the `clpr.syncTimeoutSeconds` deadline.
The client keeps the pinned IP while it appears among the permitted A or AAAA answers. Otherwise it dials the
first permitted answer and lets any RPCs on the old transport finish under their original deadlines.
Ports MUST be in `1..65535`, and IPv6 scope identifiers are unsupported. Ordinary public unicast destinations are accepted
by default. For IPv6, this means `2000::/3`, excluding the IETF special-purpose range `2001::/23`, documentation
ranges `2001:db8::/32` and `3fff::/20`, and the 6to4 range `2002::/16`.
Deployments using other unicast ranges, including local or private networks, MUST explicitly list them in the node-local
`clpr.additionalPeerEndpointCidrs` setting, for example `127.0.0.1/32,10.0.0.0/24`. The default is an empty set.
Unspecified and multicast destinations remain invalid. These checks apply independently of
`clpr.syncPeerExclusionEnabled` and do not change the peer manifest stored in consensus state.
When the client cache observes a change in `clpr.additionalPeerEndpointCidrs` or `clpr.allowDnsPeerEndpoints`, it retires existing transports before
validating the requested destination and creating a client under the new setting.

## 3.3 Concurrency Model

**Max concurrent syncs.** The endpoint module limits the number of simultaneous outbound sync calls per node via
the `clpr.maxConcurrentSyncs` parameter (default: 4). This bounds the resource consumption (threads, network
channels, CPU for proof construction) on any single node.

**Per-Channel limit.** At most one outbound sync per Channel may be in progress at any time. This prevents
redundant work — if a sync is already in progress for a Channel, the orchestrator skips it on the current tick.

**Inbound concurrency.** Inbound sync calls (from peer endpoints contacting this node) never run on the gRPC
server's event loops, which also serve HAPI; each admitted stream is handled on a small worker pool shared by all
inbound streams. A node admits at most `clpr.inboundSyncMaxStreams` inbound streams at once, and
`clpr.inboundSyncMaxStreamsPerSourceAddress` from one source address: the IPv4 address or IPv6 /64 the transport
reports for the caller, never one from a header the caller sends. Loopback callers are exempt from the
per-source-address limits. The node rejects any other stream with a gRPC `RESOURCE_EXHAUSTED` status before reading
state. An admitted stream is closed with `DEADLINE_EXCEEDED` if its caller sends no first message within
`clpr.inboundSyncFirstFrameTimeout`, after `clpr.inboundSyncIdleTimeout` without progress from the caller, or after
`clpr.syncTimeoutSeconds` in total, even while every worker is busy; a message that arrives in time counts even while
it waits for a worker. A stream counts against these limits until the call has ended and none of its work is running
or queued; a frame not yet handled when the call ends is dropped unread. The protocol sets no number of exchanges per
stream; as a Hiero receiver policy, a stream may carry three messages, two of them with a bundle, and the message over
a limit closes the stream with `RESOURCE_EXHAUSTED` before its bundle is verified. Local verification of the bundles a
caller delivers, and the bundles this node builds in reply, draw on per-second budgets for the node, the channel and
the source address; when one is exhausted the work is skipped. A positive limit or budget only delays the work it
refuses, which the peer's next sync retries. A limit or budget of zero refuses that work every time instead: zero
`clpr.inboundSyncMaxStreams` turns inbound sync off, zero `clpr.inboundSyncMaxStreamsPerSourceAddress` refuses every
caller but loopback, a zero verification budget skips every bundle it applies to, and a zero build budget sends every
reply without a bundle. Bundles then move between this node and that peer only on syncs this node starts. A refusal,
deadline close or limit close names its reason in the `clpr-sync-close-reason` trailer (`busy`, `source-address-busy`,
`first-frame-deadline`, `idle-deadline`, `lifetime-deadline`, `message-limit` or `bundle-limit`), and a Hiero sync
client that receives one retries on its next sync without counting a failure against that endpoint, up to
`clpr.syncMaxDeferralsWithoutSuccess` such closes since its last successful sync with it (Section 13.2). If
`clpr.syncPeerExclusionEnabled=true` and a peer endpoint exceeds the local ledger's `max_syncs_per_sec`, the excess
calls SHOULD also be rejected with `RESOURCE_EXHAUSTED`; when the flag is false, this local exclusion path fails open.

## 3.4 Sync Call Flow (Initiator Side)

The sync wire format (`ClprSyncPayload`) and signing scheme (`endpoint_signature`) are defined in the cross-platform
spec §1.5. On Hiero, the initiator-side flow is:

```
1. Read latest immutable state (via LatestCompleteStateNexus):
   - Channel metadata, unacknowledged messages, queue metadata

2. Construct proof bytes:
   - Build Merkle paths from state root to queue metadata and message entries
   - Include block proof with TSS signature over state root
   - Package into proof_bytes blob (see Section 5)

3. Sign the payload with the node's ECDSA secp256k1 key (per spec §1.5)

4. Open TLS gRPC connection to peer endpoint

5. Send ClprSyncPayload, receive peer's ClprSyncPayload

6. Verify the received payload locally (pre-consensus check — see Section 6.1)

7. Submit the received payload as a submitBundle HAPI transaction
```

## 3.5 Sync Call Flow (Responder Side)

```
1. Accept the caller. No transport-level authentication: TLS is confidentiality only, and the
   payload is authenticated by its proof in step 2.

2. Verify the received payload locally (pre-consensus check)
   - If verification fails, return an error response

3. Construct this node's outbound payload (same Hiero-specific steps as initiator)

4. Return ClprSyncPayload to the caller

5. Submit the caller's payload as a submitBundle HAPI transaction
```

**Asymmetry note.** The initiator pre-computes its payload before opening the channel. The responder computes
its payload upon receiving the incoming call, which blocks the gRPC thread for the duration of proof construction
(see Finding F-1 in Section 14).

---

# 4. Proof Construction (Outbound)

## 4.1 What Is Proven

When this node constructs proof bytes for a peer endpoint, it proves the following CLPR state from the Merkle tree.
The `ClprQueueMetadata` fields are defined in the cross-platform spec §1.5.

|  State Element  |                           Merkle Key Path                           |                        Purpose                         |
|-----------------|---------------------------------------------------------------------|--------------------------------------------------------|
| Queue metadata  | `CLPR_QUEUE_METADATA / {channel_id}`                                | Proves queue metadata fields per spec §1.5             |
| Message entries | `CLPR_MESSAGES / {channel_id, message_id}` for each unacked message | Proves message payloads and per-message running hashes |
| Channel config  | `CLPR_CHANNELS / {channel_id}`                                      | Proves Channel status and verifier binding             |

**Field name alignment note.** What this endpoint spec refers to as the peer's "acked_message_id" in the proof
corresponds to the peer's `received_message_id` field in `ClprQueueMetadata`. The CLPR Service uses the peer's
`received_message_id` to update the local Channel's `acked_message_id` (see cross-platform spec §4.2, step 5).

## 4.2 Proof Construction Steps

The `ClprStateProofManager` constructs proofs through the following steps:

1. **Acquire latest immutable state.** Read from the `LatestCompleteStateNexus` — the most recent state that has been
   hashed by the Platform and signed via TSS. This is the latest signed state, NOT the working state.

2. **Extract the state root hash.** The root hash of the Merkle tree is the anchor for all proofs.

3. **Build Merkle paths.** For each state element to be proven, use `MerklePathBuilder` to extract the path from the
   state root to the leaf node containing the data. Each path consists of intermediate hashes that allow the verifier
   to recompute the state root from the leaf value.

4. **Collect the block proof.** The block proof includes:

   - The state root hash
   - The round number
   - The consensus timestamp
   - TSS signature(s) over the state root (see Section 4.3)
5. **Serialize messages.** Read unacknowledged messages from the queue (`acked_message_id + 1` through
   `next_message_id - 1`, up to `max_messages_per_bundle`). Serialize each as a `ClprMessagePayload`.
6. **Package into proof bytes.** Combine the block proof, Merkle paths, queue metadata, and serialized messages
   into the opaque `proof_bytes` blob (see Section 5 for format).

## 4.3 TSS Signatures

Hiero uses a Threshold Signature Scheme (TSS) to produce aggregate signatures over state roots. The TSS
infrastructure is managed by the Platform layer. The proof constructor obtains the TSS signature as follows:

1. The Platform produces a TSS signature over the state root hash after each consensus round.
2. The `ClprStateProofManager` reads the TSS signature associated with the latest signed state.
3. This signature is included in the block proof portion of the proof bytes.

The TSS signature proves that a supermajority (weighted by stake) of consensus nodes agreed on this state root.
A verifier contract on a peer ledger can verify this signature if it knows the current Hiero network's public key
(the aggregate TSS public key derived from the roster).

**Trust anchor tracking.** The peer ledger's verifier contract must track the Hiero network's TSS aggregate
public key. The TSS aggregate public key is a separate cryptographic artifact derived from TSS key shares
distributed across the consensus roster — it is NOT the same as any individual node's TLS certificate or ECDSA signing key.

TSS public key changes (resulting from roster changes) are communicated through the proof itself. The
`TssSignedBlockProof.block_signature` embeds WRAPS chain-of-trust data that carries roster transitions.
The verifier bootstraps from a known TSS public key and accepts transitions when a proof is validly signed by
the currently trusted key but includes a new roster entry, establishing a chain of trust. This allows the
verifier to track key rotations without any out-of-band communication.

Peer endpoints are learned from the peer ledger's endpoint manifest (see Section 7.2), entirely separate from the
TSS trust anchor used for proof verification.

## 4.4 State Freshness

The endpoint MUST construct proofs from the **latest immutable (signed) state**, not from working state. Working
state may be modified by in-progress consensus rounds and is not yet covered by a TSS signature.

If the latest signed state is stale (e.g., the node is catching up after reconnect), the endpoint SHOULD defer
sync initiation until a reasonably fresh signed state is available. "Reasonably fresh" means the state's consensus
timestamp is within `clpr.maxStateAgeSeconds` (default: 30) of the current wall-clock time.

---

# 5. Proof Bytes Format

## 5.1 Overview

The `proof_bytes` field in `ClprSyncPayload` is opaque to the CLPR protocol — its internal structure is defined by
the verifier contract that will parse it. For Hiero-sourced proofs (i.e., proofs constructed by a Hiero node to be
verified by a Hiero verifier contract on a peer ledger), the format is defined in this section.

Verifier contracts for different target platforms (EVM, Hiero, Solana) parse the same proof bytes format. The
format is designed to be decodable on any platform that supports protobuf parsing and SHA-256.

## 5.2 Structure

The Hiero proof bytes are a serialized `StateProof` message, defined in
`block/stream/state_proof.proto`:

```protobuf
// From block/stream/state_proof.proto.
// For CLPR, each proven state element (queue metadata, message entries,
// channel config) is carried as a state_item_leaf within a MerklePath.
message StateProof {
  // Merkle paths proving the block's consensus timestamp and state leaves.
  // Every path is a standalone leaf-to-block-root path with
  // next_path_index = UINT32_MAX. The first path is a state-item path.
  // One path is the timestamp path.
  repeated MerklePath paths = 1;

  oneof proof {
    // TSS threshold signature over the block.
    // block_signature embeds WRAPS chain-of-trust data for roster
    // transitions, allowing verifiers to track key rotations.
    TssSignedBlockProof signed_block_proof = 2;
  }
}

message MerklePath {
  // Sibling nodes ordered from leaf to root.
  repeated SiblingNode siblings = 1;

  // Index into StateProof.paths of the next parent path (UINT32_MAX = root).
  uint32 next_path_index = 2;

  oneof content {
    bytes hash            = 3; // internal node hash (no leaf)
    bytes state_item_leaf = 4; // serialized StateItem (CLPR queue/message/channel data)
    bytes block_item_leaf = 5;
    bytes timestamp_leaf  = 6; // serialized proto.Timestamp (the block's consensus timestamp)
  }
}

message SiblingNode {
  bool  is_left = 1;
  bytes hash    = 2;
}

// From block/stream/tss_signed_block_proof.proto.
message TssSignedBlockProof {
  // Aggregated TSS signature. Includes WRAPS data for address book transitions.
  bytes block_signature = 1;
}
```

**Timestamp path.** The block root is `hashInternalNode(hashLeaf(timestamp), R)`: the block's consensus
timestamp is its left child, and `R` is the root of everything else in the block, including the state. One
entry of `paths` carries that timestamp in the clear:

```
MerklePath {
  siblings        = [ SiblingNode { is_left = false, hash = R } ]
  next_path_index = UINT32_MAX
  timestamp_leaf  = serialized proto.Timestamp
}
```

With SHA-256 hashing its canonical serialization is
`0a 22 12 20 <R: 32 bytes> 10 ff ff ff ff 0f 32 <len> <timestamp bytes>`, where the timestamp is 1 to 16 bytes.

**State-item paths.** Each other path starts at a `state_item_leaf` and climbs through the state tree and
the block tree to the block root. Its last sibling is `SiblingNode { is_left = true, hash = hashLeaf(timestamp) }`,
so it reaches the block root without the timestamp path.

Bundle proofs carry the Channel path, an optional endpoint-manifest path, the timestamp path, and one path per
message, in that order. The ledger-configuration and endpoint-manifest proofs carry one singleton path, then the
timestamp path.

## 5.3 Verification by Peer

A Hiero verifier contract on a peer ledger implements `verifyBundle()` (cross-platform spec §3.1) by:

1. **Verify TSS signature.** Validate `signed_block_proof.block_signature` against the verifier's tracked trust
   anchor for the source Hiero network. The WRAPS data embedded in `block_signature` conveys any roster
   transitions; the verifier applies these to advance its trust anchor before checking the signature.

2. **Verify Merkle paths.** For each `MerklePath` with a `state_item_leaf`, recompute the root hash by hashing
   the leaf value and walking the `siblings` entries upward. The computed root MUST match the block root
   authenticated by the TSS signature. A verifier that reads the block's consensus timestamp MUST also fold the
   timestamp path to that same root. The native Hiero verifier does not read the timestamp: `verifyBundle` skips
   the timestamp path, and `verifyConfig` requires every path of the proof to reach one root.

3. **Extract verified data.** Decode each `state_item_leaf` (a serialized `StateItem`) to obtain the
   `ClprQueueMetadata` and `ClprMessagePayload[]` return values.

## 5.4 Hash Algorithm

The Hiero Merkle tree uses **SHA-384** for internal node hashing. The running hash chain uses SHA-256 (per
cross-platform spec §4.1). The verifier contract must support both:
- SHA-384 for Merkle path verification
- SHA-256 for running hash chain verification (performed by the CLPR Service, not the verifier)

---

# 6. Bundle Reception and Transaction Submission

## 6.1 Pre-Consensus Verification

Per cross-platform spec §4.2, endpoints that submit invalid payloads pay the transaction cost and are not
reimbursed. On Hiero, the endpoint performs a **cost-saving pre-consensus check**: it executes the Channel's
verifier contract in a read-only context against the latest immutable state before submitting the HAPI transaction.
If the verifier rejects the proof, the payload is discarded and the peer endpoint receives a reputation penalty
(see Section 3.2), avoiding the wasted transaction fee.

## 6.2 Transaction Construction

After local verification succeeds, the endpoint constructs a `submitBundle` HAPI transaction:

```
TransactionBody {
  transactionID: {
    accountID: this_node_account_id,
    transactionValidStart: now,
    nonce: unique_per_submission
  }
  clprProcessSyncResult: ClprProcessSyncResultTransactionBody {
    channel_id: payload.channel_id,
    proof_bytes: payload.proof_bytes,
    remote_endpoint_signature: payload.endpoint_signature
  }
}
```

The transaction is signed with the node's account key and submitted to the standard ingest pipeline. Per
cross-platform spec §1.5, the signer's public key is recovered from the ECDSA signature — no explicit
`remote_endpoint_public_key` field is needed.

**Naming note.** The `clprProcessSyncResult` / `ClprProcessSyncResultTransactionBody` HAPI transaction type maps
to the cross-platform spec's `submitBundle` pseudo-API. A rename to `clprSubmitBundle` /
`ClprSubmitBundleTransactionBody` SHOULD be considered for consistency with the cross-platform terminology.

## 6.3 Submission Path

The `submitBundle` transaction enters the consensus pipeline through the **normal gossip path**. It is gossiped to
all nodes, ordered by consensus, and processed in the `handle()` phase like any other HAPI transaction. There is no
fast path or special treatment.

**Rationale.** The normal gossip path ensures:
- All nodes process the bundle in the same order (deterministic state transitions).
- The bundle is covered by the running hash of events, making it part of the auditable consensus history.
- No special infrastructure is needed — the existing transaction pipeline handles everything.

**Deduplication.** Multiple nodes may receive the same sync payload and submit it independently. Per cross-platform
spec §4.2 (replay defense), only the first submission succeeds. Subsequent submissions are rejected, and the
submitting endpoint pays the transaction cost.

## 6.4 Submission Failure Handling

|                             Failure Mode                              |                                                              Endpoint Behavior                                                              |
|-----------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| Transaction rejected at ingest (e.g., throttled)                      | Retry with exponential backoff (see Section 13)                                                                                             |
| Transaction fails post-consensus (verification failure)               | No retry — the proof was invalid. Record peer reputation penalty.                                                                           |
| Transaction fails post-consensus (replay — messages already received) | No retry — another endpoint submitted first. This is normal.                                                                                |
| Network partition prevents submission                                 | Buffer the payload and retry when connectivity is restored, up to `clpr.maxPayloadBufferAge` (default: 60 seconds). Discard stale payloads. |

---

# 7. Endpoint Management

## 7.1 Local Endpoint Identity

Each Hiero consensus node can publish its own CLPR endpoint using its address-book entry and local HAPI TLS
configuration.

**Roster reading.** The `RosterObserver` component reads the active roster from state on startup and watches for
roster change events. Each node's CLPR endpoint identity is derived from:

| CLPR Endpoint Field |                                      Source                                       |
|---------------------|-----------------------------------------------------------------------------------|
| `service_endpoint`  | Node's gRPC service endpoint (IP + CLPR port)                                     |
| `tls_certificate`   | Node's HAPI TLS certificate (DER-encoded); not used by the network                |
| `ecdsa_signing_key` | Node's ECDSA secp256k1 public key (33 bytes compressed, or 64 bytes uncompressed) |
| `account_id`        | Node's account ID (serialized as bytes, 20 bytes for Hiero)                       |

For CLPR self-publication with the default settings, configure a reachable IPv4 address in the `ipAddressV4` field of a HAPI service
endpoint in the node's address book. The publisher selects the first such entry in address-book order. It uses
that entry's port for plaintext or `grpc.tlsPort` when the node has a HAPI TLS certificate. A node with only
domain-name entries skips self-publication until a numeric endpoint is available. With
`clpr.publishDnsEndpoints=true`, the publisher selects the first IPv4 address or valid ASCII DNS hostname,
skipping malformed entries. The manifest stores the name verbatim. Only the dialing node resolves it.

Set `clpr.publishDnsEndpoints` through the network properties file (`0.0.121`). All nodes use this value when
deciding whether to rebuild the manifest. A node-local override can cause nodes to write different consensus state.

**Returning to numeric publication.** First put a reachable IPv4 entry ahead of each hostname in the address
book and restart with the updated book. For private addresses, allow the corresponding
`clpr.additionalPeerEndpointCidrs` on dialing nodes. Check the published address and port with
`yahcli clpr get-endpoint-manifest` and let connected peers receive the numeric manifest before disabling DNS dialing.
Set `clpr.publishDnsEndpoints=false` in file `0.0.121`. If the manifest still lists hostnames, reconciliation
rebuilds it without waiting for an upgrade. Domain-only nodes drop out when that construction closes. If every
node is domain-only, the resulting manifest has no dial targets.

The endpoint count from the active roster is used for per-endpoint throttle calculation
(`max_bundles_per_sec / num_endpoints`).

## 7.2 Peer Endpoints

Peer endpoints come from the peer ledger's **endpoint manifest**. There is no endpoint-to-endpoint discovery RPC.

**Endpoint manifest.** Each ledger publishes a `ClprEndpointManifest` (readable via `getEndpointManifest`) listing
its endpoints, each with a service endpoint and TLS CA certificate. The peer's manifest is proven and cached on the
Channel record (`Channel.endpoint_manifest` / `endpoint_manifest_version`):

- at `createChannel`, from the proven manifest returned by `verifyConfig`, retaining the declared-order
  prefix that fits both this ledger's `max_peer_endpoints` and the 16,384-byte serialized manifest ceiling;
- mid-life, when a `submitBundle` verifier response carries a `new_endpoint_manifest` whose version strictly
  advances the stored one, applying the same count and byte bounds.

Zero `max_peer_endpoints` disables only the count bound. The byte ceiling always applies, including to
certificate, account, address, and protobuf-framing bytes. An ASCII hostname can use 253 bytes, compared with
15 for a dotted IPv4 address or 39 for an IPv6 address in hexadecimal notation. Longer names increase the encoded
input a peer must verify and can reduce the number of endpoints that fit in its retained manifest. See [Peer manifest storage ceiling](#peer-manifest-storage-ceiling)
for oversized-entry handling and configuration migration.

## 7.3 Reciprocity-Based Peer Selection

Endpoints SHOULD prefer to sync with peers that reciprocate by providing messages in return. The endpoint module
tracks a reciprocity score per known peer:

- Peers that provide bundles with messages during sync get a reputation bonus.
- Peers that only request messages without providing any get deprioritized.
- This naturally converges on efficient pairings where both sides do useful work.
- Freeloading cannot be faked — providing a valid bundle with messages requires having actual messages to send.

## 7.4 Configuration Propagation

Changes to the local ledger configuration are propagated by the CLPR Service's lazy config version mechanism
(cross-platform spec §1.3), not by the endpoint module. The endpoint reads peer throttle values from Channel
state on each sync tick, so config updates are automatically reflected.

---

# 8. State Access Patterns

## 8.1 Read Path: Proof Construction

When constructing proofs for outbound syncs, the endpoint reads from the **latest immutable (signed) state**
obtained via `LatestCompleteStateNexus`. This state is:

- Immutable — no concurrent writes.
- Hashed — all Merkle hashes are computed, enabling path extraction.
- Signed — covered by a TSS signature, making it provable.

**Thread safety.** Reading from immutable state requires no synchronization. The `LatestCompleteStateNexus` provides
a reference-counted state reservation, ensuring the state is not garbage collected while the proof constructor holds
a reference. The endpoint MUST release the reservation promptly after proof construction completes.

**Contention.** Proof construction does NOT contend with consensus rounds. The latest signed state is a snapshot
that is never modified. The Platform produces a new signed state after each round, replacing the old one. The
endpoint may hold a reference to an older state while a new one is being produced — this is safe and expected.

## 8.2 Read Path: Sync Orchestration

The sync orchestrator reads Channel metadata (status, message IDs, peer roster) to decide which Channels
need syncing and which peer endpoint to select. These reads also come from the latest immutable state.

## 8.3 Write Path: Transaction Submission

All writes to CLPR state (processing bundles, updating ack IDs, enqueuing Control Messages) happen through
the standard `handle()` phase of the transaction pipeline. The endpoint module does NOT write directly to state.
Instead, it constructs HAPI transactions that, when processed post-consensus, modify state through the CLPR
Service handlers.

This separation ensures:
- All state modifications go through consensus (deterministic across all nodes).
- No concurrent write contention between the endpoint module and the handle pipeline.
- State integrity is maintained by the same mechanisms that protect all other Hiero state.

## 8.4 Working State vs. Signed State

The endpoint module MUST NOT read from working state for proof construction or sync decisions. Working state is
being actively modified by the handle pipeline and:
- Is not covered by a TSS signature (cannot be proven to peers).
- May be inconsistent if read during a handle round.
- May be rolled back if the round fails.

The only acceptable read source for the endpoint module is the latest immutable state.

---

# 9. Configuration

All CLPR endpoint configuration parameters are defined in the `ClprConfig` configuration record, accessible via
the standard Hiero configuration system. Parameters prefixed with `clpr.` in property files.

## 9.1 Core Parameters

|        Parameter        |   Type    | Default |                              Description                              |
|-------------------------|-----------|---------|-----------------------------------------------------------------------|
| `clpr.enabled`          | `boolean` | `false` | Master enable switch. When false, the endpoint module is dormant.     |
| `clpr.maxBundlesPerSec` | `int`     | `100`   | Total bundle submission capacity per second. Divided among endpoints. |

## 9.2 Sync Parameters

|                             Parameter                              |    Type     |    Default     |                                                         Description                                                          |
|--------------------------------------------------------------------|-------------|----------------|------------------------------------------------------------------------------------------------------------------------------|
| `clpr.maxConcurrentSyncs`                                          | `int`       | `4`            | Maximum simultaneous outbound sync calls per node.                                                                           |
| `clpr.syncTimeoutSeconds`                                          | `int`       | `30`           | Deadline shared by DNS lookup and streaming sync.                                                                            |
| `clpr.maxPayloadBufferAge`                                         | `long` (ms) | `60000`        | Maximum age of a buffered inbound payload before discard.                                                                    |
| `clpr.maxStateAgeSeconds`                                          | `int`       | `30`           | Maximum acceptable age of signed state for proof construction.                                                               |
| `clpr.inboundSyncMaxStreams`                                       | `int`       | `32`           | Node-local. Inbound sync streams admitted at once; `0` turns inbound sync off.                                               |
| `clpr.inboundSyncMaxStreamsPerSourceAddress`                       | `int`       | `4`            | Node-local. Inbound streams admitted at once from one IPv4 address or IPv6 /64; loopback callers are exempt.                 |
| `clpr.inboundSyncFirstFrameTimeout`                                | `Duration`  | `2s`           | Node-local. Longest wait for an admitted caller's first frame; must be positive.                                             |
| `clpr.inboundSyncIdleTimeout`                                      | `Duration`  | `10s`          | Node-local. Longest wait for an inbound caller's next frame, or for it to read the reply; must be positive.                  |
| `clpr.inboundVerificationsPerSecond[PerChannel\|PerSourceAddress]` | `int`       | `4`, `2`, `2`  | Node-local. Local verifier calls per second for bundles received on inbound streams.                                         |
| `clpr.inboundBundleBuildsPerSecond[PerChannel\|PerSourceAddress]`  | `int`       | `20`, `4`, `4` | Node-local. Bundles built per second in reply to inbound streams.                                                            |
| `clpr.bundleSubmissionInFlightWindow`                              | `Duration`  | `10s`          | Node-local. Longest a submitted bundle holds back bundles for its channel that do not go beyond it; `0s` turns the hold off. |
| `clpr.bundleSubmissionStaggerStep`                                 | `Duration`  | `3s`           | Node-local. How much longer each rank waits for its turn to submit a bundle (Section 13.5); `0s` turns the wait off.         |
| `clpr.bundleSubmissionStaggerMax`                                  | `Duration`  | `9s`           | Node-local. Longest any node waits for its turn to submit a bundle (Section 13.5).                                           |

`clpr.syncTimeoutSeconds` must be positive too, and each inbound sync timeout must be at most `Long.MAX_VALUE`
nanoseconds (about 292 years), the longest delay the node's deadline timer accepts. `clpr.bundleSubmissionInFlightWindow`
must not be negative and has the same upper bound, since the node measures it in nanoseconds. A value outside these
bounds fails configuration validation.

## 9.3 Peer Selection Parameters

|             Parameter              |     Type      | Default |                                           Description                                            |
|------------------------------------|---------------|---------|--------------------------------------------------------------------------------------------------|
| `clpr.reputationDecaySeconds`      | `int`         | `300`   | Half-life for peer reputation score decay.                                                       |
| `clpr.reputationSuccessBonus`      | `double`      | `1.0`   | Reputation score added for a successful sync.                                                    |
| `clpr.reputationFailurePenalty`    | `double`      | `5.0`   | Reputation score subtracted for a failed sync.                                                   |
| `clpr.recentPeerPenaltyFactor`     | `double`      | `0.5`   | Weight multiplier for a peer selected on the previous tick.                                      |
| `clpr.publishDnsEndpoints`         | `boolean`     | `false` | Network-wide; set through `0.0.121`. Publish address-book domain names.                          |
| `clpr.allowDnsPeerEndpoints`       | `boolean`     | `false` | Node-local. Resolve and dial DNS names that peers publish.                                       |
| `clpr.additionalPeerEndpointCidrs` | `Set<String>` | empty   | Node-local IPv4/IPv6 CIDRs for additional peer destinations, such as a local or private network. |

## 9.4 Retry Parameters

|               Parameter               |  Type  | Default |                                               Description                                                |
|---------------------------------------|--------|---------|----------------------------------------------------------------------------------------------------------|
| `clpr.retryInitialDelayMs`            | `long` | `1000`  | Initial delay for exponential backoff on transient failures.                                             |
| `clpr.retryMaxDelayMs`                | `long` | `30000` | Maximum delay for exponential backoff.                                                                   |
| `clpr.retryMaxAttempts`               | `int`  | `5`     | Maximum retry attempts before circuit breaker opens.                                                     |
| `clpr.circuitBreakerCooldownSeconds`  | `int`  | `120`   | Time a circuit breaker stays open before allowing a probe.                                               |
| `clpr.syncMaxDeferralsWithoutSuccess` | `int`  | `5`     | Syncs a peer may close with a close reason between successful syncs before each counts as a failure.     |
| `clpr.syncPeerExclusionEnabled`       | `bool` | `false` | Enables local peer-exclusion heuristics such as inbound shunning and outbound circuit-breaker filtering. |

## 9.5 Throttle Parameters (Published to Peers)

Published throttle values (`ClprThrottles`) are defined in the cross-platform spec §7. On Hiero, these are
exposed as `ClprConfig` properties with the `clpr.` prefix (e.g., `clpr.maxMessagesPerBundle`,
`clpr.maxQueueDepth`, `clpr.maxSyncsPerSec`, etc.). Hiero-specific default values are TBD and will be calibrated
based on benchmarking of proof construction latency and transaction throughput impact (see Findings A-1 and A-3
in Section 14).

---

# 10. Lifecycle Management

## 10.1 Startup

The endpoint module starts during the node's standard initialization sequence, after the Platform layer and
application services have been initialized:

1. **gRPC registration.** Register `ClprEndpointService` on the node's gRPC server. The service is always
   registered regardless of the `clpr.enabled` flag (the flag is checked dynamically at call time).
2. **Configuration check.** If `clpr.enabled` is `false`, the endpoint module remains dormant. No sync threads
   are started. The gRPC service returns `UNAVAILABLE` for all calls.
3. **State initialization.** Read the latest signed state to load all active Channels, their peer rosters, and
   queue metadata into the orchestrator's in-memory structures.
4. **Roster observation.** Register with `LedgerIdentityChangeListener` to receive roster change notifications.
5. **Sync orchestrator start.** Start the sync loop thread pool. After a brief startup delay (to allow state to
   settle), begin monitoring Channels for pending outbound messages.

## 10.2 Shutdown

On graceful shutdown:

1. **Stop the sync orchestrator.** Cancel pending sync ticks. Wait for in-progress syncs to complete (up to
   `syncTimeoutSeconds`).
2. **Drain outbound connections.** Close all outbound gRPC channels.
3. **Unregister gRPC service.** The gRPC server shutdown handles this.
4. **No state cleanup needed.** All CLPR state is persistent in the Merkle tree and survives restart.

## 10.3 Node Restart

On restart, the endpoint module resumes from where it left off:

- All Channel state (queue metadata, endpoint rosters) is read from the signed state.
- The sync orchestrator rebuilds its in-memory scheduling state from the Channel metadata.
- Peer reputation is reset to baseline (it is ephemeral).
- Syncs resume on the next tick.

No messages are lost. The queue persists in state, and peers will re-transmit unacknowledged messages on subsequent
syncs.

## 10.4 State Recovery (Reconnect)

When a node performs a reconnect (re-synchronizes state from peers after falling behind), the CLPR endpoint module:

1. **Remains dormant** during the reconnect process.
2. **Resumes** after reconnect completes and the node has a valid signed state.
3. **Rebuilds** all in-memory structures from the recovered state.

During reconnect, no syncs are initiated. Inbound sync calls are rejected with `UNAVAILABLE`. Peers will retry.

## 10.5 Network Partition Recovery

If the node loses connectivity to all peer endpoints:

1. Outbound syncs fail with timeouts. Circuit breakers open for unreachable peers.
2. Messages continue to queue locally (up to `max_queue_depth`, then backpressure).
3. When connectivity is restored, circuit breakers probe and reopen.
4. Syncs resume and clear the backlog.

No manual intervention is required for partition recovery.

---

# 11. Monitoring and Metrics

## 11.1 Counters

|             Metric Name              |  Type   |                                     Description                                     |
|--------------------------------------|---------|-------------------------------------------------------------------------------------|
| `clpr.syncs.initiated`               | Counter | Total outbound sync calls initiated.                                                |
| `clpr.syncs.completed`               | Counter | Total outbound sync calls that completed successfully.                              |
| `clpr.syncs.failed`                  | Counter | Total outbound sync calls that failed (timeout, error, verification failure).       |
| `clpr.syncs.received`                | Counter | Total inbound sync calls received from peers.                                       |
| `clpr.bundles.submitted`             | Counter | Total `submitBundle` transactions submitted to the ingest pipeline.                 |
| `clpr.bundles.accepted`              | Counter | Total bundles accepted post-consensus.                                              |
| `clpr.bundles.rejected`              | Counter | Total bundles rejected post-consensus (replay, verification failure, etc.).         |
| `clpr.bundles.rejected.replay`       | Counter | Bundles rejected specifically due to replay (already-received messages).            |
| `clpr.bundles.rejected.verification` | Counter | Bundles rejected due to proof verification failure.                                 |
| `clpr.bundles.rejected.hashMismatch` | Counter | Bundles rejected due to running hash chain mismatch.                                |
| `clpr.bundles.rejected.oversized`    | Counter | Bundles rejected due to exceeding size limits.                                      |
| `clpr.bundles.rejected.closed`       | Counter | Bundles rejected because the Channel is CLOSED.                                     |
| `clpr.messages.sent`                 | Counter | Total messages enqueued in outbound queues (all Channels).                          |
| `clpr.messages.received`             | Counter | Total messages received via bundles (all Channels).                                 |
| `clpr.messages.acked`                | Counter | Total messages acknowledged by peers.                                               |
| `clpr.controlMessages.sent`          | Counter | Total Control Messages enqueued (ConfigUpdate).                                     |
| `clpr.misbehavior.detected`          | Counter | Total locally detected misbehavior events (excess frequency, duplicate submission). |

## 11.2 Gauges

|             Metric Name             | Type  |                   Description                   |
|-------------------------------------|-------|-------------------------------------------------|
| `clpr.channels.active`              | Gauge | Number of Channels in ACTIVE status.            |
| `clpr.channels.paused`              | Gauge | Number of Channels in PAUSED status.            |
| `clpr.channels.closing`             | Gauge | Number of Channels in CLOSING status.           |
| `clpr.channels.drained`             | Gauge | Number of Channels in DRAINED status.           |
| `clpr.queue.depth.{channel_id}`     | Gauge | Current outbound queue depth per Channel.       |
| `clpr.peers.reachable.{channel_id}` | Gauge | Number of reachable peer endpoints per Channel. |
| `clpr.syncs.inflight`               | Gauge | Current number of in-progress outbound syncs.   |

## 11.3 Histograms

|            Metric Name             |   Type    |                                     Description                                      |
|------------------------------------|-----------|--------------------------------------------------------------------------------------|
| `clpr.sync.duration`               | Histogram | Duration of outbound sync calls (ms).                                                |
| `clpr.proof.construction.duration` | Histogram | Time to construct proof bytes (ms).                                                  |
| `clpr.bundle.submission.latency`   | Histogram | Time from receiving a sync payload to submitting the transaction (ms).               |
| `clpr.bundle.consensus.latency`    | Histogram | Time from submitting a bundle transaction to it being processed post-consensus (ms). |
| `clpr.proof.size`                  | Histogram | Size of constructed proof bytes (bytes).                                             |

## 11.4 Health Indicators

|                 Indicator                  |                               Condition                               |
|--------------------------------------------|-----------------------------------------------------------------------|
| `clpr.healthy`                             | At least one active Channel has at least one reachable peer endpoint. |
| `clpr.stateStale`                          | The latest signed state is older than `maxStateAgeSeconds`.           |
| `clpr.allCircuitBreakersOpen.{channel_id}` | All peer endpoints for a Channel have open circuit breakers.          |

---

# 12. Security Considerations

## 12.1 DDoS Protection on the gRPC Endpoint

The `ClprEndpointService` is exposed on the node's gRPC port and is reachable by any network participant. The
following protections apply:

- **Connection-level rate limiting.** The gRPC server SHOULD limit the number of concurrent connections from a
  single IP address. This reuses the node's existing gRPC server configuration.
- **Request-level rate limiting.** The endpoint module tracks inbound sync frequency per `(channel_id,
  remote_endpoint_account_id)` pair. If `clpr.syncPeerExclusionEnabled=true` and a peer exceeds
  `max_syncs_per_sec`, subsequent calls are rejected with `RESOURCE_EXHAUSTED` without processing. The default
  false setting makes this path observational and fail-open.
- **Payload size enforcement.** The gRPC server enforces `max_sync_bytes` at the frame level. Payloads
  exceeding this size are rejected before deserialization.
- **TLS requirement.** All channels MUST use TLS. Plaintext channels to the CLPR endpoint are rejected.

## 12.2 Peer Authentication

Peer authentication is **proof-based**, not identity-based. There is no on-chain peer endpoint roster to verify
against. Instead:

1. **TLS layer.** Provides transport encryption. No certificate matching against a roster.
2. **Proof verification.** Any peer that provides a valid bundle proof (verified by the Channel's verifier
   contract) is legitimate. The proof is self-authenticating via the verifier.
3. **Payload signature.** The `endpoint_signature` is used for local misbehavior detection (excess frequency
   tracking per signer). It is NOT used for admission control.
4. **Optional shunning.** Peers that send invalid data or abuse rate limits are shunned locally only when
   `clpr.syncPeerExclusionEnabled=true`.

## 12.3 Malicious Payload Protection

Per cross-platform spec §4.2, fabricated messages and replays are detected by the bundle verification algorithm.
On Hiero, the endpoint adds these additional layers:

- **Oversized payloads.** Rejected at the gRPC frame level per `max_sync_bytes` before deserialization.
- **Malformed proofs.** Rejected by the local pre-consensus verifier check (Section 6.1). The peer receives
  a reputation penalty.

## 12.4 Unresponsive Peers

Peer endpoints that are consistently unresponsive are handled by the circuit breaker pattern (Section 13).
Additionally:

- If **all** peer endpoints for a Channel have open circuit breakers, the endpoint module logs a warning and
  emits the `allCircuitBreakersOpen` health indicator.
- The sync orchestrator continues periodic probes (circuit breaker half-open state) to detect recovery.
- No human intervention is required for transient unresponsiveness.
- For **permanent** unresponsiveness (all peers gone), recovery requires the peer ledger to publish an updated
  endpoint manifest (Section 7.2).

## 12.5 DUPLICATE_BROADCAST (Dropped)

DUPLICATE_BROADCAST was considered but dropped -- on-chain evidence cannot cryptographically prove sync direction
(who initiated), and the economic harm (duplicate gas spend) is mitigated by natural endpoint deduplication
strategies.

## 12.6 Local Misbehavior Detection

Misbehavior detection is strictly local (cross-platform spec §1.6). On Hiero, the endpoint module's inbound
sync frequency tracker (Section 12.1) detects excess-frequency violations by remote peer endpoints. When
detected and `clpr.syncPeerExclusionEnabled=true`, the offending peer endpoint is shunned — no cross-ledger
report is sent. With the default false setting, the tracker cannot cause local sync admission to fail.

## 12.7 Node Account Security

The endpoint module submits `submitBundle` transactions signed by the node's account key. On Hiero, consensus
node accounts are privileged. The endpoint module MUST NOT expose the node's signing keys (neither the ECDSA
secp256k1 endpoint signing key nor the account key) through any external interface. All signing operations happen
within the node process.

---

# 13. Error Handling and Resilience

## 13.1 Retry Strategy

Failed syncs are retried with **capped exponential delay**, including connection failures and stream timeouts:

```
delay = min(retryInitialDelayMs * 2^attempt, retryMaxDelayMs)
```

Retry pacing remains active when `clpr.syncPeerExclusionEnabled=false`. Successful syncs reset the delay.
The `clpr.syncTimeoutSeconds` deadline covers the complete streaming exchange. When peer exclusion is enabled,
the maximum number of consecutive retries before opening the circuit breaker is `retryMaxAttempts`.

## 13.2 Circuit Breaker Pattern

Each peer endpoint has an independent circuit breaker with three states:

```
┌─────────┐    retryMaxAttempts       ┌──────┐
│ CLOSED  │ ──── failures ───────────> │ OPEN │
│ (normal)│                            │(fail)│
└────┬────┘                            └──┬───┘
     ^                                    │
     │         ┌───────────┐              │
     │ success │ HALF-OPEN │  cooldown    │
     └─────────│ (probing) │ <────────────┘
               └───────────┘
```

- **CLOSED:** Normal operation. Failures increment a counter.
- **OPEN:** When peer exclusion is enabled, sync attempts to this peer are skipped. After
  `circuitBreakerCooldownSeconds`, transition to
  HALF-OPEN.
- **HALF-OPEN:** A single probe sync is attempted. If it succeeds, transition to CLOSED. If it fails, transition
  back to OPEN.

A sync that ends because the peer does not have the Channel yet (`NOT_FOUND`), or because the peer closed it with a
`clpr-sync-close-reason` trailer and that reason's status (Section 3.3), is not a failure: it changes neither the
breaker, the retry delay nor the peer's reputation, and the Channel's next tick tries again. The peer names a close
reason and the client cannot check it, so for closes with a close reason this holds only for the first
`clpr.syncMaxDeferralsWithoutSuccess` (default 5) by one peer endpoint since the client's last successful sync with
it; each further one counts as a failure until a sync with that endpoint succeeds. `NOT_FOUND` is not counted. A
deadline the client reaches on its own carries no such trailer and still counts as a failure.

## 13.3 Channel-Level Resilience

When peer exclusion is enabled and all peer endpoints for a Channel have open circuit breakers:

1. Outbound messages continue to queue (up to `max_queue_depth`).
2. The orchestrator continues probing (via half-open circuit breakers) on each tick.
3. If `max_queue_depth` is reached, new `sendMessage` calls are rejected with `MAX_QUEUE_DEPTH_EXCEEDED`.
4. When any peer endpoint recovers, syncs resume and clear the backlog.

## 13.4 Graceful Degradation

|          Condition           |                                                Behavior                                                |
|------------------------------|--------------------------------------------------------------------------------------------------------|
| CLPR disabled at runtime     | Endpoint module goes dormant. No syncs, no gRPC service. Existing state preserved.                     |
| No active Channels           | Endpoint module runs but does nothing. No resource consumption beyond the tick timer.                  |
| All Channels PAUSED          | Outbound syncs continue. Inbound bundles with out-of-order responses rejected. `sendMessage` rejected. |
| Channel PAUSED               | See PAUSED handling below.                                                                             |
| Channel CLOSING              | See CLOSING handling below.                                                                            |
| Node catching up (reconnect) | Endpoint dormant until state is recovered.                                                             |
| Signed state unavailable     | Syncs deferred until signed state is available (startup or reconnect edge case).                       |

**PAUSED Channel handling.** Per cross-platform spec §2.1.1, PAUSED indicates a response ordering violation
detected during `submitBundle`. Inbound bundles containing out-of-order responses are rejected — nothing is
processed, nothing dispatched, no acks updated. On Hiero, the sync orchestrator reads Channel status from
immutable state and:

- Continues initiating outbound syncs for the PAUSED Channel (queued messages and acks still flow).
- Continues accepting inbound sync calls for the PAUSED Channel.
- Rejects inbound bundles with out-of-order responses. When a bundle arrives with correctly ordered responses,
  the Channel auto-resumes to ACTIVE and the bundle is processed normally.

**CLOSING Channel handling.** CLOSING indicates a graceful close initiated by an admin or observed in a peer's
proven queue metadata. Per the canonical [Channel status transitions](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md#211-channel-status-transitions),
closing stops new local Data Messages while existing traffic drains. On Hiero:

- Rejects new local `sendMessage` calls.
- Continues initiating outbound syncs and accepting inbound sync calls (queued messages and acks still flow).
- Dispatches inbound Data Messages normally, charges the Connector under the normal execution rules, and
  enqueues the application's response. Incoming Response Messages are delivered to the originating application.
- Propagates the Channel status through `ClprQueueMetadata.status` in the next proven bundle. The peer then
  enters CLOSING and rejects new local `sendMessage` calls on its side.
- Transitions to DRAINED when no unacknowledged outbound Data Messages remain. Response Messages generated for
  the peer's remaining Data Messages may still be unacknowledged and continue draining in DRAINED.

**DRAINED Channel handling.** DRAINED indicates this side's outbound Data Messages have all been acknowledged;
Response Messages may still be in flight. On Hiero:

- Rejects new local `sendMessage` calls.
- Continues accepting inbound sync calls and initiating outbound syncs, including propagation of DRAINED status.
- Dispatches arriving Data Messages normally, charges the Connector, and enqueues responses while the peer drains.
- Transitions automatically to CLOSED only when the peer's proven status is DRAINED or CLOSED and the entire
  outbound queue, including generated Response Messages, has been acknowledged
  (`acked_message_id >= next_message_id - 1`).

**CLOSED Channel handling.** Normal syncs end; the endpoint MUST deliver a final proven
close-notification bundle carrying CLOSED status and the final acknowledgement point to the peer, as required by
[the canonical endpoint close-notification obligation](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md#34-endpoint-close-notification-obligation).
The endpoint retries until the peer accepts the bundle or rejects it because its Channel is already CLOSED.
The peer can then complete its DRAINED → CLOSED transition using the final acknowledgement. If delivery is
permanently unavailable, the peer's admin may use the DRAINED → CLOSED recovery path (`ClprDeleteChannel` on the
DRAINED Channel). That path does not check acknowledgements, so Response Messages without a proven
acknowledgement may be left undelivered.

**Implementation status.** The Hiero endpoint does not yet send the close-notification. Once a Channel is CLOSED,
the sync orchestrator unschedules it and inbound sync sessions for it are refused. A peer that has not yet met
its own DRAINED → CLOSED condition can therefore stay DRAINED until its admin uses the recovery path. Tracked
in [#28315](https://github.com/hiero-ledger/hiero-consensus-node/issues/28315).

## 13.5 Submission Deduplication

Multiple nodes on the same Hiero network may receive the same sync payload and independently submit
`submitBundle` transactions. Per cross-platform spec §4.2, only the first submission succeeds. To reduce wasted
duplicate submissions, the nodes take turns submitting each bundle (`ClprBundleSubmitter`,
`ClprSubmissionStagger`):

- **Who goes first.** For each bundle, every node ranks the roster the same way: the ids of the nodes with weight,
  in ascending order, rotated left by the bundle's digest (the SHA-256 of the Channel id and the payload, whose
  first eight bytes are read as a signed `long`, modulo the number of nodes). The rotation follows the bundle, so
  the node that goes first, and pays, changes from one bundle to the next. A node outside that list, such as a
  node with zero weight, ranks after all of them.
- **How long a node waits.** The node of rank `r` waits `r × clpr.bundleSubmissionStaggerStep`, at most
  `clpr.bundleSubmissionStaggerMax` (Section 9.2). Rank 0 submits at once. A zero step or maximum turns the wait
  off, and a single-node roster never waits. A node therefore submits a bundle it holds no later than
  `clpr.bundleSubmissionStaggerMax` after verifying it, unless the bundle has landed by then; if the nodes before
  it are down, or their copies fail or have not landed, the next node in turn delivers it.
- **What runs before and after the wait.** A node verifies the bundle and decides whether it is worth submitting
  before it waits; only the gossip is delayed, on a timer. When its turn comes, the node checks again that CLPR is
  enabled, that gossip is available and that the platform is not freezing, and re-reads the Channel from its
  working state, which is never older than the latest signed state. It skips the bundle if the Channel shows
  everything the bundle applies (its messages, its acknowledgement, and any trust anchor, manifest, status or
  configuration update it carries), or if a submission it has gossiped meanwhile carries the bundle. Otherwise it
  submits.
- **While a bundle waits.** A replay of the same bytes is answered without verifying it again. The bundle holds
  back bundles for its Channel that do not go beyond it, as a submission in flight does, and its in-flight window
  (`clpr.bundleSubmissionInFlightWindow`) starts at its turn. At most 64 bundles wait at once; a bundle that would
  wait beyond that is not submitted on that sync.
- **Metrics and logs.** `clpr.bundleSubmissionsDeferred` counts bundles that waited for their turn;
  `clpr.bundleSubmissionsSkipped_superseded` those skipped at their turn because they had landed;
  `clpr.bundleSubmissionsTakenOver` those submitted at their turn because they had not; and
  `clpr.bundleSubmissionsSkipped_too_many_deferred` those not submitted because too many bundles were waiting. The
  skips and takeovers are also logged at `INFO`, at most once a minute, with the Channel id.

**Choosing the step.** The node of rank `b` skips the copy of the node of rank `a < b` only if that copy is
visible in its working state by its turn. So `(b − a) × clpr.bundleSubmissionStaggerStep` should cover how much
earlier node `b` can hold the bundle than node `a`, plus the time from a node's gossip to a state that shows the
bundle. The defaults are placeholders until that time is measured.

These are best-effort optimizations. The protocol is correct regardless of duplicate submissions.

---

# 14. Inconsistencies and Findings

This section documents places where the Hiero endpoint implementation may conflict with or require clarification
from the cross-platform spec or design doc, and assumptions that should be validated.

## 14.1 Contradictions and Ambiguities

### F-1: Sync Bidirectionality and gRPC Service Definition

The cross-platform spec defines the `ClprEndpointService` as a **unary** RPC:

```protobuf
rpc sync(ClprSyncPayload) returns (ClprSyncPayload);
```

The design doc (Section 3.1.4) describes the sync as "bidirectional within a single call" where both sides
exchange payloads. The unary RPC achieves this — the initiator sends a payload and receives one in return. However,
this means the **responder must compute its payload synchronously** during the RPC handler, which blocks the gRPC
thread for the duration of proof construction. On Hiero, proof construction involves reading the Merkle tree and
building paths, which may take non-trivial time.

**Risk:** If proof construction takes longer than the gRPC deadline, the sync fails. The `syncTimeoutSeconds`
parameter must be calibrated to account for proof construction time on both sides.

**Recommendation:** Benchmark proof construction latency under production state sizes. If it exceeds 1-2 seconds,
consider switching to a bidirectional streaming RPC or a two-call pattern (request/response separated).

### F-2: Pre-Consensus Verifier Execution

The design doc (Section 3.1.4) states: "Endpoints MUST verify the proof before submitting transactions to their
own ledger." On Hiero, the verifier is a native service callback within the node. The endpoint must execute this
verifier locally before submitting the transaction. However, the verifier needs access to the Channel's state
(to know which verifier contract to use, the Channel's status, etc.).

**Assumption:** The local verifier execution reads from the latest immutable state. If the Channel's verifier
has been updated in a more recent (not yet signed) round, the endpoint's local check and the post-consensus
check may use different verifiers. This is acceptable — the post-consensus check is authoritative — but it means
the endpoint might waste a transaction fee if the verifier changed between the local check and consensus.

### F-3: Proof Bytes Portability

Section 5 of this spec defines the `StateProof` format (from `block/stream/state_proof.proto`) as the
encoding for Hiero-sourced `proof_bytes`. However, the cross-platform spec notes (Section 1.5) that the
encoding format is "under review" and Jasper is examining XDR as an alternative for gas efficiency on
Ethereum. If the proof bytes format changes to XDR, the Hiero-side proof construction code must change,
but the Hiero verifier contract interface (`verifyBundle` accepting opaque `bytes`) remains stable.

**Action needed:** Finalize the proof bytes encoding format before implementing the verifier contracts for
non-Hiero platforms.

### F-4: TSS Signature Availability

This spec assumes TSS signatures are available over every signed state. The current Hiero TSS implementation
may not produce signatures at every round — it depends on the TSS participation rate and threshold. If a TSS
signature is not available for the latest signed state, the proof constructor cannot produce a valid proof.

**Mitigation:** The proof constructor SHOULD fall back to the most recent state that has both a TSS signature
and is within `maxStateAgeSeconds`. If no such state exists, defer syncing.

**Action needed:** Confirm with the Platform team the guarantees around TSS signature frequency.

### F-5: Merkle Tree Hash Algorithm

Section 5.4 states the Merkle tree uses SHA-384. This MUST be confirmed against the actual `MerkleTree`
implementation, as hash algorithm discrepancies between the proof constructor and the verifier contract would
cause all proofs to fail. The Platform's `MerkleTree` has historically used SHA-384 for internal node hashing,
but this should be verified for the specific state elements being proven.

### F-6: `submitBundle` Transaction Payer

The design doc states that the endpoint submitting a bundle pays the transaction cost and is reimbursed by the
Connector's margin. On Hiero, the node's account signs the `submitBundle` transaction. This means the node's
account must have sufficient hbar balance to pay for bundle transactions. For high-traffic Channels, this
could require significant ongoing balance.

**Open question:** Should there be a mechanism to pre-fund node accounts specifically for CLPR bundle
submissions? On Hiero, node accounts are typically funded by the network treasury, but CLPR's economic model
assumes the Connector reimburses the submitting endpoint per-message.

### F-7: Deduplication Inefficiency

On Hiero, a peer endpoint may legitimately contact all Hiero nodes because any node can submit the bundle.
DUPLICATE_BROADCAST was considered as a misbehavior type but dropped (see Section 12.5). Duplicate submissions
are handled by the deduplication heuristics in Section 13.5.

### F-8: Endpoint Bond on Hiero

Per cross-platform spec §2.3, no separate CLPR-specific bond is required on Hiero because consensus nodes are
permissioned. However, the spec notes this may change. The endpoint module should be designed to support optional
bonding even though it is not required initially.

## 14.2 Hiero Architecture Constraints

### A-1: State Read Latency

Proof construction requires reading multiple state elements (queue metadata, individual messages, Merkle paths).
The Merkle tree is stored in `VirtualMap` instances backed by disk. For large queues with many unacked messages,
reading all messages and building Merkle paths may be I/O bound.

**Mitigation:** The `maxMessagesPerBundle` limit bounds the number of messages that must be read. Proof
construction should use batch reads where possible.

### A-2: gRPC Thread Pool Contention

The CLPR endpoint shares the gRPC thread pool with all HAPI services. Proof construction on the responder side
(which happens synchronously during the RPC handler) could block threads needed for regular HAPI traffic.

**Mitigation:** Proof construction SHOULD be offloaded to a dedicated thread pool. The gRPC handler should
accept the incoming payload, dispatch proof construction asynchronously, and return the result when ready
(within the gRPC deadline).

### A-3: Transaction Throughput Impact

Each sync round from each Channel may generate a `submitBundle` transaction from every node on the network.
For a network with N nodes and C active Channels, this is up to `N * C` transactions per sync round. At the
derived sync interval (e.g., if `max_syncs_per_sec = 10` with 30 endpoints → 3-second interval) and a 30-node
network with 5 Channels, this could be up to `30 * 5 / 3 = 50` additional transactions per second when all
Channels have pending messages. The deduplication heuristics (Section 13.5) should reduce this significantly,
but the impact on the node's transaction throughput budget must be evaluated.

## 14.3 Assumptions to Validate

|  #  |                                                                   Assumption                                                                   |                           Validation Path                           |
|-----|------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------|
| V-1 | TSS signatures are available for every (or nearly every) signed state.                                                                         | Consult Platform team.                                              |
| V-2 | The Merkle tree uses SHA-384 for internal node hashing.                                                                                        | Verify against `MerkleTree` implementation.                         |
| V-3 | `LatestCompleteStateNexus` provides reference-counted reservations that prevent GC of held state.                                              | Verify against Platform SDK source.                                 |
| V-4 | The gRPC server supports registering additional services after initial configuration (for conditional CLPR enablement).                        | Verify against `GrpcServerManager`.                                 |
| V-5 | Node HAPI TLS certificates are DER-encoded and suitable for a TLS server. Node ECDSA secp256k1 signing keys are available or can be generated. | Verify against node certificate generation code and key management. |
| V-6 | `LedgerIdentityChangeListener` SPI fires on all roster change types (join, leave, key rotation).                                               | Verify SPI contract and existing listeners.                         |
| V-7 | The ingest pipeline can handle `submitBundle` as a new transaction type without special handling.                                              | Verify transaction dispatch and throttle configuration.             |
| V-8 | Proof construction from `VirtualMap`-backed state can complete within 2 seconds for typical queue depths.                                      | Benchmark required.                                                 |

### Peer manifest storage ceiling

Channel completion and manifest-update bundles retain only the declared endpoint prefix
that fits both `max_peer_endpoints` and a 16 KiB serialized `ClprEndpointManifest` ceiling.
The 16,384-byte `MAX_STORED_MANIFEST_BYTES` value is a consensus protocol constant, not
a node-local configuration setting. Changing it changes transaction acceptance and retained
state, so it requires a coordinated protocol upgrade.
The byte ceiling includes certificates, account identifiers, addresses, and protobuf framing,
and applies even when `max_peer_endpoints` is zero. Oversized endpoint entries and all
following entries are discarded before state or peer-cache writes. Oversized manifest
framing (the service address and version alone) rejects the entire transaction. For a
`submitBundle`, this intentionally rolls back the bundle's messages and acknowledgements
as well as its manifest update; the handler does not silently skip an invalid manifest and
partially apply the bundle.

The bundled ledger configuration sets `max_peer_endpoints` to 100. This default seeds
ledgers that use the bundled configuration at genesis. A node-local configuration file
keeps its own value, and existing ledger state is not rewritten by changing the bundled
resource. Updating an existing ledger's count limit requires a configuration update or
an upgrade file that explicitly sets `maxPeerEndpoints`. The byte ceiling applies to
existing ledgers independently of that migration, including ledgers whose count limit
remains zero. These bounds limit retained state; they do not replace the planned fee
model for retained storage.

Verifier execution is separately paid by the transaction payer at the ordinary
`ContractCall` gas price, including congestion and the active exchange rate. The payer
must cover the gas reservation before the verifier is dispatched. Successful parent
transactions refund unused gas; a failed parent replays the charge for gas already
consumed after state rollback, so a later invalid manifest cannot erase execution fees.
The contract handler reports billed gas before child rollback can clear record fields,
so billing is identical in BLOCKS, RECORDS, and BOTH stream modes. A dispatch that fails
before producing an EVM outcome, including a pre-execution throttle, bills zero gas.
A reverted execution still pays its reported gas.

Verifier billing is capped at 300,000 gas units across the parent operation. This is a
billing ceiling, not an execution allowance: verifier and callback gas grants still share
one parent execution budget. The shared escrow owns verifier billing; native fee
settlement detects that ownership and does not collect the same verifier gas again.
Base and applicable byte fees remain part of the normal fee schedule. For user dispatches,
fees already charged plus the gas reservation and any possible endpoint penalty cannot
exceed the signed `transactionFee`, on success or rollback. Bundles reserve headroom for
the full possible penalty before validation without collecting it; the penalty is
collected only when applicable. Unexpected internal errors retain the normal service-fee waiver and
platform alert while replaying payment for executed gas.
