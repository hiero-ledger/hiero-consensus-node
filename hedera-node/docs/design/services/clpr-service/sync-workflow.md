# CLPR Endpoint-to-Endpoint Sync (Hiero)

> Prereq: `clpr-service-spec.md` §1.5 (Sync Protocol), §4.2 (Bundle Verification),
> §5.2 (Endpoint Manifests). This doc covers the Hiero-specific orchestration: which
> classes do what, lifecycle management, and how inbound bundles transition from gRPC into
> consensus.

The protocol-level model is "every consensus node is an endpoint." Hiero realises this
without a separate endpoint identity — the consensus roster *is* the endpoint roster.

All classes live under
`hedera-node/hedera-app/src/main/java/com/hedera/node/app/workflows/clpr/`.

## Outbound proof format

The receiver reports its current verifier-defined ID in
`ClprBundleRequest.current_trust_anchor_id` (field 3). The compact Hiero
verifier advertises the following 33-byte ID:

```text
0x01 || keccak256(raw 1,096-byte hinTS verification key)
```

The first byte selects `HieroProof` version 1 for a Hiero source. The sender
uses the remaining 32 bytes to find the receiver's current hinTS key. An empty
ID or any other encoding selects the native WRAPS-bearing `StateProof`.
The tag belongs to the Hiero verifier's opaque ID format. The receiver relays
the stored ID using the existing CLPR request fields.

The compact profile uses SHA-256 block roots. A message bundle includes a
`StateProof` with its signature shortened to the verification key and aggregate
signature (2,344 bytes). If the receiver's key differs from the block signer,
the sender includes the predecessor certificates. Both the certificates and
the state proof come from the same block-proven snapshot.

A bundle may carry up to eight certificates and must fit the peer's
`max_sync_bytes`. For a longer path the sender can send certificates and a
SHA-256 adoption witness for the last key in the batch. This updates only the
receiver's anchor and can run even with an empty message queue. The sender sends
one batch per cycle and uses the anchor reported in the next request to resume
from the committed key. Witness bundles leave the received message ID unchanged.
Before sending either compact form, the sender checks its serialized proofs at
the EVM verifier's threshold of strictly more than one third.

The request guides proof construction. The receiver authorizes keys and
messages by verifying the proof. `ANCHOR_AHEAD` means the peer's anchor is
known to be ahead of the snapshot signer. `SNAPSHOT_NOT_READY` means the node
lacks a signed snapshot with enough history to make progress. Retry both with a
newer signed snapshot. For a compact request, `UNKNOWN_ANCHOR` means the key hash
is unrecognized in the available history. Check current history before treating it
as foreign to the ledger.

An `UNWITNESSED_GAP` means the sender found no usable witness endpoint within
eight links in the snapshot it used. A previously captured witness can still be
published after a key retires. If the gap persists, check for pending publication
or [historical backfill](../../explicit-key-provenance.md#production-and-consensus-admission)
before reopening with a newer anchor.

The sender records skipped compact proofs in the `clpr.hieroProofSkipped_*`
counters, by reason and channel, and rate limits the corresponding logs.
Ledger-configuration and endpoint-manifest queries use the native proof format.
See the [Hiero to EVM interoperability guide](hiero-evm-proof-interop.md) for
channel setup and the Solidity fixture tests.

## Class roles at a glance

```
                    ┌─────────────────────┐      ┌──────────────────┐
   peer →  gRPC →   │ ClprStreamingSync   │ ───► │ ClprInbound      │  admits the stream; its
                    │ Method              │      │ SyncLimits       │  permit budgets builds
                    └─────────┬───────────┘      └──────────────────┘  and verification
                              │ worker lane (off the event loop)
                    ┌─────────▼───────────┐
                    │ ClprStreamingSync   │
                    │ Session (per stream)│
                    └──┬──────────┬───────┘
   outbound (read     │           │   inbound bundle ingest
   from latest        │           │   (on the stream's permit)
   immutable state)   │           ▼
                      │      ┌──────────────────┐
                      │      │ ClprBundle       │  → AppContext.Gossip.submit(
                      │      │ Submitter        │       ClprSubmitBundleTxBody)
                      │      └──────────────────┘
                      │
                      ▼
              bundles streamed back to peer

   ┌──────────────────────────────────┐
   │ ClprChannelManager            │   background scheduler
   │ ─ owns channel sync schedule  │ ──┐
   │ ─ honours rate limits            │   │  per channel
   │ ─ implements                     │   │  outbound sync
   │   ClprChannelLifecycle        │   ▼
   └──────────────────────────────────┘  ┌──────────────────┐
                                         │ ClprEndpoint     │  Netty + grpc-java
                                         │ Client           │  client bidi stream
                                         └──────────────────┘
```

## Inbound path (peer → me)

### `ClprStreamingSyncMethod`

Server routes (in `hedera-app/.../grpc/impl/`) for `proto.ClprEndpointService`:

- `sync` is a bidirectional stream of `ClprStreamingSyncPayload`. `NettyGrpcServerManager` registers it by hand
  (`MethodType.BIDI_STREAMING`), because `GrpcServiceBuilder` only builds unary methods. `ClprStreamingSyncMethod`
  asks `ClprSyncWorkflow.openStreamingSync` for a fresh `ClprStreamingSyncSession` per stream. There is no unary
  `sync`: a peer that only speaks the old unary RPC cannot sync with this node.

`ClprStreamingSyncMethod` is a raw `ServerCallHandler`, because the gRPC server calls handlers directly on the Netty
event loops that also serve HAPI:

- **Admission.** `ClprInboundSyncLimits` must admit a stream before any session opens or state is read. A refused
  stream is closed with `RESOURCE_EXHAUSTED`. An admitted stream keeps its slot until the call has ended and none of
  its work is running or queued; a frame not yet handled when the call ends is dropped unread. Its session gets the
  stream's permit, which charges the session's bundle builds and verifier calls.
- **Threads.** The gRPC callbacks only copy a frame and queue it, or take a short step such as asking for the next
  frame or closing the call. Session work (parsing, local verification, bundle builds) runs on a per-stream
  sequential lane over a two-thread pool shared by every inbound stream, and only session work needs a worker.
- **Flow control.** The caller's next frame is requested only after the previous one is answered and the transport
  can take more, so a stream holds at most one inbound frame and one unread reply.
- **Deadlines.** A stream is closed with `DEADLINE_EXCEEDED` when its caller sends no first frame within
  `clpr.inboundSyncFirstFrameTimeout`, when it neither sends its next frame nor reads the reply for
  `clpr.inboundSyncIdleTimeout`, or once it has been open for `clpr.syncTimeoutSeconds`. A frame that arrives in time
  stops its deadline even while it waits for a worker. The timer closes the call itself, so a deadline holds even
  while every worker is busy.
- **Close reasons.** A refusal, a deadline close and a session-limit close name their `ClprSyncCloseReason` in the
  `clpr-sync-close-reason` trailer. `ClprStreamingSynchronizer` retries such a sync on its channel's next tick without recording a failure
  against the peer, up to `clpr.syncMaxDeferralsWithoutSuccess` such closes since its last successful sync with that
  peer; a deadline the client reaches on its own still counts.
- **Failures.** An unexpected exception while opening a session, starting a stream or handling a frame is logged, at
  most once a minute, with the call id; an expected status such as `UNAVAILABLE` while CLPR is disabled goes back to
  the caller as is. A stream that cannot start, for example because a deadline cannot be scheduled, is closed with
  `UNAVAILABLE`. In each case the call is closed and the stream's slot is returned. An `Error` is then rethrown, and
  one while answering a frame, such as from the transport, also ends the stream and returns its slot first.
- **Metrics.** Besides the admission metrics of `ClprInboundSyncLimits`, the handler reports in the `clpr` category
  the streams closed at each deadline (`inboundSyncFirstFrameDeadlineCloses`, `inboundSyncIdleDeadlineCloses`,
  `inboundSyncLifetimeDeadlineCloses`), the streams with a frame waiting for a worker (`inboundSyncFramesWaiting`),
  and the average milliseconds a frame waits for a worker (`inboundSyncFrameWaitMsAvg`).

There is no endpoint-discovery RPC: peers learn each other's endpoints from the on-ledger
`ClprEndpointManifest` (see `getEndpointManifest`), not by gossiping with each other.

### `ClprSyncWorkflow` / `ClprSyncWorkflowImpl`

`@Singleton`. Server-side handler.

`openStreamingSync`: rejects the stream with `UNAVAILABLE` when CLPR is disabled; otherwise returns a new
`ClprStreamingSyncSession`. The session drives the server side of the two-phase exchange: it answers the peer's
`ClprBundleRequest` with its own request and a bundle built from the latest **immutable** state, hands every bundle
the peer sends to `ClprBundleSubmitter.submitInboundBundle(...)` with the stream's permit, and replies to each
non-terminal message until either side has nothing left to send. A reply carries a bundle only if the permit's build
budget allows one.

CLPR sets no number of exchanges per stream. As a Hiero receiver policy, a session accepts an opening bundle plus one
per exchange (`MAX_BUNDLE_EXCHANGES + 1` bundles), and those plus a terminal message (`MAX_BUNDLE_EXCHANGES + 2`
messages). A Hiero client sends less: a bare request, at most `MAX_BUNDLE_EXCHANGES` bundles, then a half-close. A
message over either limit closes the stream with `RESOURCE_EXHAUSTED` and the `message-limit` or `bundle-limit` close
reason, with the limit and the count in the description. The message limit is checked before the message is parsed,
and the bundle limit before its bundle is verified. A terminal message or a half-close within the limits still ends
the stream with `OK`. A client that runs longer sessions resumes on a new stream; the bundles it sent within the
limits were handled as usual.

### `ClprInboundSyncLimits`

Node-local limits on the work callers of this node's `sync` RPC can start, created once by `NettyGrpcServerManager`
and shared by the plain and TLS ports. The node's own outbound syncs are not counted or charged.

A caller's source address is its IPv4 address, or its IPv6 /64, as the transport reports it. Callers behind one NAT
or proxy therefore share a source address, and so can a whole peer ledger; no header a caller sends is used in its
place. Per-source-address limits skip loopback callers, and callers the transport reports no IP address for share the
source address `unknown`.

- **Streams.** At most `clpr.inboundSyncMaxStreams` admitted streams, and `clpr.inboundSyncMaxStreamsPerSourceAddress`
  per source address. A refused stream is closed with the `busy` or `source-address-busy` close reason, and the peer
  retries on its next sync. Zero `clpr.inboundSyncMaxStreams` turns inbound sync off, and zero
  `clpr.inboundSyncMaxStreamsPerSourceAddress` refuses every caller but loopback. A refused peer's bundles then reach
  this node only on syncs this node starts, and it starts one for a channel only while it has messages queued for the
  peer, is closing the channel, or has a manifest version the peer has not seen. If every endpoint a peer can reach
  refuses it, messages from that peer wait until one of those holds.
- **Verification.** Each local verifier call for a bundle received on an inbound stream is charged before it runs:
  `clpr.inboundVerificationsPerSecond` node-wide, `...PerChannel` and `...PerSourceAddress`. A call is counted, not
  metered by gas, because the EVM reports most of the gas limit as used whatever the call costs. An exhausted budget
  skips the bundle with `BUSY` inside this node; the session still replies, and the peer resends the bundle from the
  same receive position on its next cycle. A zero budget skips every bundle it applies to (for `...PerSourceAddress`,
  every caller's but loopback's).
- **Bundle builds.** `clpr.inboundBundleBuildsPerSecond` node-wide, `...PerChannel` and `...PerSourceAddress`. An
  exhausted budget sends the reply without a bundle. With a zero budget, peers get this node's bundles, and the
  acknowledgements they carry, only on syncs this node starts.

The per-source-address budgets default to the per-channel ones, so a peer ledger behind one address still gets a
channel's full budget, and no one address takes more than half of the node's. A charge applies to the node's, the
channel's and the source address's budgets, or to none of them.

Decisions are reported as `clpr` metrics: `inboundSyncStreamsOpen`, `inboundSyncStreamsRejected`,
`inboundSyncStreamsRejectedPerSourceAddress`, `inboundVerifications`, `inboundVerificationsDenied`,
`inboundBundleBuilds` and `inboundBundleBuildsDenied`. Each refusal and denial is logged at DEBUG; refused streams are
summarized at WARN, and exhausted budgets at INFO, at most once a minute each.

### `ClprBundleSubmitter`

`@Singleton`. Wraps a received `ClprSyncPayload` into a `ClprSubmitBundleTransactionBody`
and submits via `AppContext.Gossip.submit(TransactionBody)` — the same path used by
TSS and Hints submissions.

The node pays for each submission, so a bundle is submitted only if `ClprBundlePrevalidator` accepts it and it moves
its channel forward:

- The same bytes get the same answer for a minute without being verified again, unless a later state could change it.
- The bundle must be aligned with this node's view of its channel and advance it. A bundle ahead of that view, or one
  that repeats the last applied bundle to an active channel, is skipped. An acknowledgement does not count when the
  next message to acknowledge is a DATA message and the bundle carries no reply, since consensus acknowledges a DATA
  message only with its reply. On a `PAUSED` channel, any bundle with messages advances it, since consensus resumes
  the channel. So does a bundle with messages while this ledger's configuration is newer than the one last sent on the
  channel and the outbound queue has room for it, since consensus then sends the configuration to the peer.
- For `clpr.bundleSubmissionInFlightWindow` after a submission, a bundle for the same channel is submitted only if it
  goes beyond what committed state and every submission still in flight carry together: a message delivered or
  acknowledged past all of them, or a change to the channel's state while none of them makes one. The hold ends sooner
  once committed state shows the submission landed: its messages and the acknowledgement consensus applies reached,
  and every trust anchor, manifest, status or configuration update it carried applied. A submission whose gossip fails
  holds nothing back.
- Nothing is submitted while the platform is `FREEZING`; the status is checked before and after verification.
- A bundle received on an inbound stream is verified only if the stream's permit allows the verifier call. If not,
  it is skipped with `BUSY` and not remembered, so the same bytes are verified when the peer resends them.
- A payload over `jumboTransactions.ethereumMaxCallDataSize` is rejected before it is hashed to look up an earlier
  answer. Since encoding adds to the payload, the verifier call data is checked against the same limit before the
  verifier runs. Either rejection is summarized at INFO at most once a minute with the byte count, the limit, and
  whether the raw payload or the encoded call data was over it.
- The nodes take turns, so that normally one of them pays for each bundle (`ClprSubmissionStagger`, spec §13.5).
  Every node ranks the nodes with weight for the bundle by rotating their ids, in ascending order, by the bundle's
  digest; the node of rank `r` waits `r × clpr.bundleSubmissionStaggerStep`, at most
  `clpr.bundleSubmissionStaggerMax`, and rank 0 does not wait. The checks above run before the wait, on the caller's
  thread; only the gossip waits, on a timer, and the bundle holds back its channel as a submission in flight from
  then on, with its window starting at its turn. At its turn the node repeats the enabled, gossip and `FREEZING`
  checks, reads the channel again from the working state, and submits the bundle unless the channel shows everything
  it applies or a submission it gossiped meanwhile carries it. Replays of a waiting bundle are answered from memory.
  At most 64 bundles wait at once; one more is not submitted on that sync. Counters:
  `clpr.bundleSubmissionsDeferred`, `clpr.bundleSubmissionsTakenOver`, and
  `clpr.bundleSubmissionsSkipped_superseded` / `_too_many_deferred`.

The minute an answer is kept, the in-flight window and the wait for a turn are measured on a monotonic clock, so a
step of the wall clock neither stretches nor ends them.

Skipped bundles are counted per reason as `clpr` metrics (`bundleSubmissionsSkipped_<reason>`), next to
`bundleSubmissions`.

Key Hiero choices:
- **No `SignatureMap`.** The platform event-level signature is the endpoint's signature
for the bundle (spec §1.5 endpoint signature). The transaction body therefore must be
in `networkAdmin.nodeTransactionsAllowList`, which it is by default.
- The submission turns into a `CLPR_SUBMIT_BUNDLE` HAPI tx that
`ClprSubmitBundleHandler` then handles in normal consensus.

## Outbound path (me → peer)

### `ClprChannelManager`

`@Singleton`. Implements `ClprChannelLifecycle`. The orchestrator.

Lifecycle (called from `Hedera.java`):
- `start()` — at network up: create scheduler, hydrate `endpoints` cache from
`ClprLedgerConfiguration`, populate the active-channel set from
`ReadableChannelStore`.
- `stop()` — at shutdown: cancel scheduler, drain in-flight syncs.
- `onChannelActivated(channelId)` — add to schedule.

Per-tick logic (background thread):
- Read the channel from committed state. Cancel its timer when its status is `CLOSED`.
- For each scheduled channel, pick a peer using a reciprocity-biased heuristic
(spec §5.2). Bounded by `clpr.maxConcurrentSyncs` (semaphore).
- Acquire a per-channel lock (one in-flight sync per channel at a time).
- Build the request payload (queue metadata + outbound bundle) from the latest immutable
state.
- Call `ClprSynchronizer.synchronize(...)` (bound to `ClprStreamingSynchronizer`), which opens one
streaming `sync` call via `ClprEndpointClient.sync(...)`. On timeout (`clpr.syncTimeoutSeconds`) or error,
apply circuit-breaker / retry policy (`clpr.retryInitialDelayMs`,
`clpr.retryMaxDelayMs`, `clpr.retryMaxAttempts`,
`clpr.circuitBreakerCooldownSeconds`); decay peer reputation
(`clpr.reputationDecaySeconds`). Open circuit breakers remove peers from the candidate
set only when `clpr.syncPeerExclusionEnabled=true`; the default false setting keeps those
signals observational. Failed syncs still defer the next attempt using capped exponential delay between
`clpr.retryInitialDelayMs` and `clpr.retryMaxDelayMs`, independently of the exclusion flag. Successful syncs
reset that delay, so an unavailable endpoint is retried periodically rather than on every scheduler tick. A
peer's `NOT_FOUND`, or a close that names a `ClprSyncCloseReason` with its status, is not a failure: it leaves the
breaker, the retry delay and the reputation unchanged, so the channel's next tick tries again. The peer names a close
reason and this node cannot check it, so `ClprPeerSelector` counts each peer's closes since its last successful sync,
and once there are more than `clpr.syncMaxDeferralsWithoutSuccess` (default 5) each further one is a failure. These
closes are counted per reason as `clpr` metrics (`outboundSyncsDeferred_<reason>`), and the ones recorded as failures
as `outboundSyncDeferralsCountedAsFailures`.
- Each bundle the peer streams back is handed to `ClprBundleSubmitter` to ingest the peer's
outbound (i.e. our inbound) messages. The client reads at most the cycle's bundle limit plus two messages from the
peer: its answer to our request, one answer per bundle we send, and a terminal message. A peer that sends more is cut
off, and the sync counts as a failure.

### `ClprEndpointClient`

Outbound gRPC client. Netty + grpc-java `ClientCalls` for the bidirectional-streaming
`proto.ClprEndpointService/sync` RPC. Marshallers are byte-array based — payloads
are pre-serialised `ClprStreamingSyncPayload` bytes — so the client does not need the protobuf service stub
generated. `sync(deadline)` returns a `ClprStreamingSyncCall` with the deadline set at the start of peer lookup.

Peer destinations use numeric IPv4 or IPv6 by default, with a port in `1..65535`. DNS publication is a
Hiero-local extension for test networks such as Solo. Set `clpr.allowDnsPeerEndpoints=true` on each node that
dials these names. A ledger that publishes them also sets `clpr.publishDnsEndpoints=true` through its network
properties file (`0.0.121`).

DNS lookup and streaming sync share the `clpr.syncTimeoutSeconds` deadline. The client applies its address
policy to each returned IP and dials a permitted one directly. It keeps the current IP while the answer still
contains it. If the name stops resolving or has no permitted addresses, the client retires the cached transport.
Scoped IPv6 is unsupported. By default, outbound sync uses ordinary public unicast addresses. The default IPv6 range
is `2000::/3`, excluding IETF special-purpose `2001::/23`, documentation `2001:db8::/32` and `3fff::/20`, and
6to4 `2002::/16`. A node that intentionally syncs over other unicast ranges, including local or private networks,
lists those ranges in the node-local `clpr.additionalPeerEndpointCidrs` setting. In Solo, use the Service or Pod
CIDR containing the IPs returned for the peer's DNS name. Example values follow.

```properties
clpr.additionalPeerEndpointCidrs=127.0.0.1/32,10.0.0.0/24
```

The setting is empty by default and does not alter the peer's stored manifest. Choose ranges that match the
deployment; unspecified and multicast destinations remain invalid. Endpoint validation applies to both TLS and
plaintext clients, independently of `clpr.syncPeerExclusionEnabled`.
On the next client lookup after either endpoint policy setting changes, the cache retires all existing transports before validating
the requested destination and creating a client under the new setting.

## Wiring (Dagger)

- `ClprSyncWorkflowInjectionModule.java` binds `ClprSyncWorkflowImpl → ClprSyncWorkflow`
  and `ClprChannelManager → ClprChannelLifecycle`. Included from
  `WorkflowsInjectionModule`.
- `Hedera.java` calls `daggerApp.clprChannelManager().start()` / `.stop()`.
- `HederaInjectionComponent` exposes `clprChannelManager()` and `clprSyncWorkflow()`.
- `StandaloneModule` provides a no-op `ClprChannelLifecycle` for the standalone
  executor (no live sync orchestration in that context).

## Important invariants / gotchas

- The sync workflow reads **immutable state**, not handle-thread state. Inbound bundle
  ingestion happens via the regular consensus path (`ClprSubmitBundleHandler`), so
  causality with other transactions is preserved by consensus order.
- `ClprBundleSubmitter` is the only place in production code that submits a
  `CLPR_SUBMIT_BUNDLE` body. Never submit one from a user transaction or a test fixture
  expecting normal signing — the empty `SignatureMap` will fail signature verification
  unless the payer is a node and the body is in `nodeTransactionsAllowList`.
- A genesis network has empty `endpoints` and no channels, so
  `ClprChannelManager` does nothing until an admin populates the config and the first
  channel is completed.
- gRPC service for sync is **separate** from the HAPI gRPC service — different proto
  service, different Netty service registrations.
- **Transport.** `sync` is served on the same listeners as HAPI (`grpc.port` plaintext,
  `grpc.tlsPort` TLS); there is no dedicated CLPR port and no mutual TLS. A node whose HAPI TLS
  certificate and key (`netty.tlsCrt.path` / `netty.tlsKey.path`) exist advertises `grpc.tlsPort`
  and that certificate (DER) in its `ClprEndpoint.tls_certificate` (`ClprHapiTlsEndpoint`);
  otherwise it advertises its address-book HAPI port with an empty `tls_certificate`. Peers dial
  over TLS iff `tls_certificate` is non-empty, and **do not verify** the certificate or hostname —
  TLS gives confidentiality only; authenticity comes from the state proofs in the payload.

## Spec-step → code mapping cheat sheet

|           Spec            |                                              Code                                               |
|---------------------------|-------------------------------------------------------------------------------------------------|
| §1.5 sync RPC             | `ClprStreamingSyncMethod` → `ClprStreamingSyncSession`                                          |
| §1.5 endpoint signature   | platform event-level signature; `ClprBundleSubmitter` empty `SignatureMap`                      |
| §1.6 misbehaviour (local) | `ClprInboundSyncLimits`; `ClprPeerSelector` exclusion, gated by `clpr.syncPeerExclusionEnabled` |
| §4.2 bundle verification  | `ClprSubmitBundleHandler` (consensus path)                                                      |
| §5.2 endpoint manifests   | `ClprChannelManager` dial targets from `Channel.endpoint_manifest`                              |
| §6.2 lifecycle hooks      | `ClprChannelLifecycle` ↔ `ClprChannelManager`                                                   |
