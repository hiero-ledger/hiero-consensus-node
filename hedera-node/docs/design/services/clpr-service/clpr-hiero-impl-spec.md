# CLPR Hiero Implementation Specification

Current channel setup uses a single `createChannel` transaction. See the [channel handler](handlers.md#clprcreatechannelhandler) for the active flow.

This document maps CLPR to Hiero's native constructs. The canonical
[CLPR Protocol Specification](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md)
is the normative source for protocol behavior, including channel lifecycle semantics; its requirements take
precedence over summaries here. See the [Hiero platform specification](clpr-hiero-spec.md) for platform choices
and the [README](README.md) for the current implementation documentation map.

For architectural rationale, see the canonical
[CLPR Design Document](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service.md).

---

## Table of Contents

1. [HAPI Transaction Definitions](#1-hapi-transaction-definitions)
2. [State Schema](#2-state-schema)
3. [Service Implementation](#3-service-implementation)
4. [Endpoint Implementation](#4-endpoint-implementation)
5. [Verifier Integration](#5-verifier-integration)
6. [Connector Authorization](#6-connector-authorization)
7. [Application Dispatch](#7-application-dispatch)
8. [Security Model](#8-security-model)
9. [Configuration](#9-configuration)
10. [Fee Schedule](#10-fee-schedule)
11. [Platform-Specific Gaps and Decisions](#11-platform-specific-gaps-and-decisions)
12. [Inconsistencies and Findings](#12-inconsistencies-and-findings)

---

# 1. HAPI Transaction Definitions

Each pseudo-API from the cross-platform spec section 6 maps to either a HAPI transaction (state-modifying operation
that goes through consensus) or a HAPI query (read-only operation). All transactions are submitted as
`TransactionBody` oneofs through the standard HAPI gRPC pipeline. All queries follow the standard HAPI
`Query`/`Response` pattern.

## 1.1 TransactionBody Oneofs

The following new `oneof` variants are added to `TransactionBody`:

|       Hiero operation       |      HAPI Transaction Type      |   TransactionBody oneof field   |                        Authority                        |
|-----------------------------|---------------------------------|---------------------------------|---------------------------------------------------------|
| `updateLedgerConfiguration` | `ClprUpdateLedgerConfiguration` | `clprUpdateLedgerConfiguration` | CLPR admin (council key)                                |
| `createChannel`             | `ClprCreateChannel`             | `clprCreateChannel`             | Any payer with a valid peer proof                       |
| `deleteChannel`             | `ClprDeleteChannel`             | `clprDeleteChannel`             | CLPR admin (ACTIVE/PAUSED → CLOSING → DRAINED → CLOSED) |
| `createConnector`           | `ClprCreateConnector`           | `clprCreateConnector`           | Payer and connector identity key                        |
| `topUpConnector`            | `ClprTopUpConnector`            | `clprTopUpConnector`            | Connector admin                                         |
| `withdrawConnectorBalance`  | `ClprWithdrawConnectorBalance`  | `clprWithdrawConnectorBalance`  | Connector admin                                         |
| `deleteConnector`           | `ClprDeleteConnector`           | `clprDeleteConnector`           | Connector admin                                         |
| `submitBundle`              | `ClprSubmitBundle`              | `clprSubmitBundle`              | Any (typically endpoint)                                |
| `redactMessage`             | `ClprRedactMessage`             | `clprRedactMessage`             | CLPR admin                                              |

**Note:** There is no `reportMisbehavior` transaction. Misbehavior detection and enforcement are strictly
local (see cross-platform spec §1.6).

**Note:** `sendMessage` is a **system contract method**, not a HAPI transaction. Application smart contracts
call it directly from EVM execution context. See [section 6](#6-connector-authorization) for details.

**Note:** `registerEndpoint` and `deregisterEndpoint` from spec section 6.5 are **not implemented** on Hiero.
Endpoints are derived automatically from the active roster (see [section 4](#4-endpoint-implementation)).

**Note:** `updateEndpointRoster` from spec section 6.2 is **not implemented**. Peer endpoints are learned from the
peer ledger's endpoint manifest, cached on the Channel (`Channel.endpoint_manifest`).

## 1.2 Protobuf Message Definitions

### 1.2.1 Configuration Management

```protobuf
// Updates this ledger's local CLPR configuration.
// Requires the CLPR admin key (governing council).
// ConfigUpdate control messages are lazily enqueued on each Channel at the
// next interaction (see cross-platform spec §1.3).
//
// The chain_id and protocol_version are immutable — they are set at genesis
// from configuration properties and cannot be changed via this transaction.
// The timestamp is set automatically to the consensus timestamp.
message ClprUpdateLedgerConfigurationTransactionBody {
  // The configuration to update. chain_id, protocol_version, and timestamp
  // are ignored — chain_id and protocol_version are immutable (set at genesis),
  // timestamp is set by the handler.
  ClprLedgerConfiguration configuration = 1;
}
```

### 1.2.2 Channel Management

```protobuf
// Any payer can open a channel after the verifier authenticates the peer configuration.
message ClprCreateChannelTransactionBody {
  bytes channel_id = 1;
  bytes salt = 2;
  proto.ContractID verifier_contract = 3;
  bytes peer_verifier = 4;
  bytes config_proof_bytes = 5;
  bytes endpoint_manifest_proof_bytes = 6;
}

// Initiates close of a Channel.
// When called on a PENDING Channel, the Channel is deleted immediately
// (no drain phase needed since no messages have been exchanged).
// When called on ACTIVE or PAUSED, transitions to CLOSING (the
// ClprQueueMetadata.status reflects the Channel status and is propagated to
// the peer). New local sendMessage calls are rejected; inbound messages
// continue to be dispatched normally. When the peer acks all outbound Data
// Messages, the Channel transitions to DRAINED. Response Messages may still
// be generated and drain in DRAINED. Transitions to CLOSED when the peer is
// DRAINED or CLOSED and all outbound messages have been acknowledged.
// An admin may also move a stuck DRAINED Channel directly to CLOSED (the
// recovery path when the peer's close-notification cannot be delivered);
// this does not wait for outstanding acknowledgements.
// See cross-platform spec §2.1.1 for the full status transition table.
message ClprDeleteChannelTransactionBody {
  bytes channel_id = 1;
}
```

### 1.2.3 Connector Management

```protobuf
// Creates a connector on a channel.
message ClprCreateConnectorTransactionBody {
  bytes channel_id = 2;
  bytes connector_id = 3;     // keccak256(publicKey || salt)
  Key identity_key = 4;       // Ed25519 or ECDSA_secp256k1 transaction signer
  bytes salt = 5;
  ContractID connector_contract = 6;
  Key admin_key = 7;
  uint64 locked_stake = 8;
}

// Adds funds to a Connector's balance.
message ClprTopUpConnectorTransactionBody {
  bytes channel_id = 1;
  bytes source_connector_address = 2;
  uint64 amount = 3;
}

// Withdraws surplus funds from a Connector's balance (not locked stake).
message ClprWithdrawConnectorBalanceTransactionBody {
  bytes channel_id = 1;
  bytes source_connector_address = 2;
  uint64 amount = 3;
}

// Deletes a connector and returns its locked stake to the recipient.
message ClprDeleteConnectorTransactionBody {
  bytes channel_id = 1;
  bytes connector_id = 2;
  AccountID stake_recipient = 3;
}
```

### 1.2.4 Messaging

```protobuf
// Sends a cross-ledger message via a Connector.
message ClprSendMessageTransactionBody {
  bytes channel_id = 1;
  // Address of the Connector's authorization contract on the local ledger.
  // This is the key used to look up the Connector in the CONNECTORS state store
  // (i.e., the source_connector_address component of the ClprConnectorKey).
  bytes connector_id = 2;
  // Destination application address on the peer ledger.
  bytes target_application = 3;
  // Opaque application payload.
  bytes message_data = 4;
}

// Submits a bundle received from a peer endpoint for on-chain processing.
// The signer's identity is recovered from the ECDSA signature via ecrecover
// and matched against registered ecdsa_signing_key entries in the Channel's
// endpoint roster — no explicit public key field is needed.
message ClprSubmitBundleTransactionBody {
  bytes channel_id = 1;
  // Opaque bundle payload from ClprSyncPayload.bundle_payload. Contains the
  // state proof, message data, and Merkle paths/signatures for the verifier.
  bytes bundle_payload = 2;
  // ECDSA secp256k1 endpoint signature from ClprSyncPayload.endpoint_signature.
  // Signed data: keccak256(channel_id || bundle_payload).
  bytes remote_endpoint_signature = 3;
}

// Redacts a message from the outbound queue before delivery.
message ClprRedactMessageTransactionBody {
  bytes channel_id = 1;
  uint64 message_id = 2;
}
```

### 1.2.5 Transaction Records

Each CLPR transaction produces a `TransactionRecord` with a standard `TransactionReceipt`. Specific result fields:

- `ClprSendMessage` records include the assigned `message_id` in the receipt.
- `ClprSubmitBundle` records include the count of messages processed, any generated response message IDs,
  and a list of slash events (if any).
- A successful `ClprCreateChannel` creates an ACTIVE channel with the submitted ID.
- `ClprCreateConnector` identifies the connector by `(channel_id, connector_id)`.

## 1.3 Query Definitions

| Pseudo-API (spec section 6) |          HAPI Query Type          |            Response Type             |
|-----------------------------|-----------------------------------|--------------------------------------|
| `getLedgerConfiguration`    | `ClprGetLedgerConfigurationQuery` | `ClprGetLedgerConfigurationResponse` |
| `getQueueDepth`             | `ClprGetQueueDepthQuery`          | `ClprGetQueueDepthResponse`          |
| `getConnector`              | `ClprGetConnectorQuery`           | `ClprGetConnectorResponse`           |

```protobuf
message ClprGetLedgerConfigurationQuery {
  QueryHeader header = 1;
}

message ClprGetLedgerConfigurationResponse {
  ResponseHeader header = 1;
  ClprLedgerConfiguration configuration = 2;
}

message ClprGetQueueDepthQuery {
  QueryHeader header = 1;
  bytes channel_id = 2;
}

message ClprGetQueueDepthResponse {
  ResponseHeader header = 1;
  uint64 depth = 2;
  uint32 max = 3;
}

message ClprGetConnectorQuery {
  QueryHeader header = 1;
  bytes channel_id = 2;
  bytes source_connector_address = 3;
}

message ClprGetConnectorResponse {
  ResponseHeader header = 1;
  ClprConnector connector = 2;
}
```

### 1.3.1 Sync Query (Endpoint-to-Endpoint, Existing Prototype)

The existing prototype defines `ClprSyncQuery` and `ClprSyncResponse` for the endpoint-to-endpoint gRPC service.
These remain as they are in the prototype, served by the `ClprEndpointService` gRPC server (see
[section 4](#4-endpoint-implementation)), separate from the on-ledger HAPI queries.

## 1.4 Signing Requirements

|           Transaction           |                               Required Signers                               |
|---------------------------------|------------------------------------------------------------------------------|
| `ClprUpdateLedgerConfiguration` | CLPR admin key (Hedera council key, file `0.0.150` or equivalent system key) |
| `ClprCreateChannel`             | Transaction payer only                                                       |
| `ClprDeleteChannel`             | CLPR admin key                                                               |
| `ClprCreateConnector`           | Transaction payer + connector identity key                                   |
| `ClprTopUpConnector`            | Connector admin key                                                          |
| `ClprWithdrawConnectorBalance`  | Connector admin key                                                          |
| `ClprDeleteConnector`           | Connector admin key                                                          |
| `ClprSubmitBundle`              | Transaction payer only (typically consensus node account)                    |
| `ClprRedactMessage`             | CLPR admin key                                                               |

The **CLPR admin key** is a new system entity key, analogous to the address book admin key. It is stored in state
as part of the CLPR service's system entity configuration and is controlled by the Hedera governing council.

---

# 2. State Schema

All CLPR state is stored in Hiero's Merkle state tree alongside other service state (accounts, tokens, etc.),
making it directly provable via Hiero state proofs and TSS signatures.

## 2.1 Service Name

The CLPR service registers state under the service name `"ClprService"`.

## 2.2 Schema Version

Initial schema: `V0650ClprSchema` (version `0.65.0`, matching the anticipated release).

## 2.3 State Definitions

### 2.3.1 Singletons

|        State Key        |           Type            |                                                                                                                                                                                                        Description                                                                                                                                                                                                         |
|-------------------------|---------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `LEDGER_CONFIGURATION`  | `ClprLedgerConfiguration` | This ledger's local CLPR configuration (chain_id, protocol_version, throttles, timestamp). Created at genesis with `chain_id` = `eip155:<contracts.chainId>` and `protocol_version` from `clpr.protocolVersion`. The `chain_id` and `protocol_version` are immutable after creation, except that post-upgrade setup replaces a `chain_id` outside the `eip155` namespace (such as the 0.79 default `hiero:localnet`) once. |
| `LOCAL_LEDGER_METADATA` | `ClprLocalLedgerMetadata` | Local metadata: generated ledger ID, roster hash used for current config, next short ledger ID. Exists in prototype.                                                                                                                                                                                                                                                                                                       |

### 2.3.2 Key-Value Stores

|        State Key         |         Key Type         |         Value Type         |                                                     Description                                                      |
|--------------------------|--------------------------|----------------------------|----------------------------------------------------------------------------------------------------------------------|
| `CHANNELS`               | `bytes(32)` (channel_id) | `ClprChannel`              | All registered Channels.                                                                                             |
| `CONNECTORS`             | `ClprConnectorKey`       | `ClprConnector`            | Registered Connectors, keyed by `(channel_id, source_connector_address)`.                                            |
| `CONNECTOR_INDEX`        | `ClprConnectorIndexKey`  | `ClprConnectorKey`         | Cross-chain mapping: `(channel_id, source_connector_address)` to local Connector. Used to resolve incoming messages. |
| `MESSAGE_QUEUE`          | `ClprMessageKey`         | `ClprMessageValue`         | Outbound message queue entries, keyed by `(channel_id, message_id)`. Exists in prototype.                            |
| `MESSAGE_QUEUE_METADATA` | `ClprLedgerId`           | `ClprMessageQueueMetadata` | Per-Channel queue metadata. Exists in prototype, but will be rekeyed to `channel_id`.                                |
| `LEDGER_CONFIGURATIONS`  | `ClprLedgerId`           | `ClprLedgerConfiguration`  | Peer ledger configurations (remote configs adopted via state proofs). Exists in prototype.                           |

### 2.3.3 New Protobuf State Messages

```protobuf
// Full Channel state stored on-ledger.
message ClprChannel {
  // --- Identity ---
  bytes channel_id = 1;          // 32-byte primary key
  string chain_id = 2;              // CAIP-2 identifier of the peer
  bytes service_address = 3;        // Peer's CLPR service address

  // --- Peer Configuration ---
  Timestamp peer_config_timestamp = 4;

  // --- Verifier (immutable after registration) ---
  AccountID verifier_contract = 5;  // Hiero account of the verifier system contract
  bytes verifier_fingerprint = 6;   // Code hash or built-in identity hash (informational)

  // --- Status ---
  ClprChannelStatus status = 7;

  // --- Outbound Queue Metadata ---
  uint64 next_message_id = 8;
  uint64 acked_message_id = 9;
  bytes sent_running_hash = 10;     // 32 bytes

  // --- Inbound Queue Metadata ---
  uint64 received_message_id = 11;
  bytes received_running_hash = 12; // 32 bytes

  // --- Lazy Config Propagation ---
  // Consensus timestamp of the last configuration propagated on this Channel.
  Timestamp last_config_timestamp = 13;
}

enum ClprChannelStatus {
  PENDING = 0;  // Historical channel state
  ACTIVE = 1;
  PAUSED = 2;
  CLOSING = 3;
  DRAINED = 4;
  CLOSED = 5;
}
```

At channel registration, `verifier_fingerprint` is the Keccak-256 hash of the deployed
verifier's bytecode, or 32 zero bytes if a custom verifier has no available bytecode. The
contract service stores bytecode under the contract's numeric ID, so the bytecode is read with
that ID even when the channel names the verifier by its EVM address or alias.
Built-in verifiers instead use fixed identity hashes computed as
`keccak256(UTF8("hiero.clpr.builtin-verifier/" + name))`:

| Verifier address |      Permanent name       |                         Fingerprint (hex)                          |
|------------------|---------------------------|--------------------------------------------------------------------|
| `0x16e`          | `hiero-tss`               | `9a0239cbc7be7e16347b8bfe6ab37f7a55d4eb688a0c8b6b141cc5035acac51e` |
| `0x16f`          | `besu-qbft`               | `9bb5a67f672529e6928db26e11d0a93f56f2f3581fda619f737e3e1615c3e909` |
| `0x171`          | `ethereum-sync-committee` | `962abc985d9e3cd97cc8598b2399f85e948187d8e56cbb988b4dad04e60c398c` |
| `0x173`          | `canton`                  | `8779a561b39aa363dda50c36f7df7e7e11262d62a1c3114752f5691271d984a9` |

The `BuiltinVerifierIdentity` enum in the CLPR API module defines these names. The Sei
verifier system contract at `0x170` is not a supported built-in verifier: it halts every call
with `NOT_SUPPORTED`, and channel creation rejects it like any other address without a
smart-contract account. Numeric contract IDs and their corresponding 20-byte EVM addresses
resolve to the same fingerprint. These permanent names identify verifier types and remain
unchanged across native implementation updates. Registration debug logs additionally include
readable names and addresses, such as `Besu QBFT (0x16f)`; display labels do not affect the
hash. Custom verifiers are logged as `Deployed contract` alongside their contract ID and
bytecode fingerprint. Existing channel fingerprints are not rewritten.

**Channel Status Transitions** (see also cross-platform spec section 2.1.1):

|   From    |    To     |                                                          Trigger                                                          |
|-----------|-----------|---------------------------------------------------------------------------------------------------------------------------|
| (new)     | `ACTIVE`  | `ClprCreateChannel` verifies the peer and the channel ID.                                                                 |
| `PENDING` | (deleted) | Admin: `ClprDeleteChannel` on a PENDING Channel (immediate deletion)                                                      |
| `ACTIVE`  | `PAUSED`  | Auto: response ordering violation during `ClprSubmitBundle`                                                               |
| `ACTIVE`  | `CLOSING` | Admin: `ClprDeleteChannel`, or peer's `ClprQueueMetadata.status` is `CLOSING`/`DRAINED`/`CLOSED`                          |
| `PAUSED`  | `ACTIVE`  | Auto: peer fixes ordering (if admin hasn't closed)                                                                        |
| `PAUSED`  | `CLOSING` | Admin: `ClprDeleteChannel`, or peer status is `CLOSING`/`DRAINED`/`CLOSED`; drain requires valid response ordering        |
| `CLOSING` | `DRAINED` | Auto: peer has acknowledged all outbound Data Messages; responses may still be in flight                                  |
| `DRAINED` | `CLOSED`  | Auto: peer is `DRAINED`/`CLOSED` and all outbound messages, including responses, are acknowledged                         |
| `DRAINED` | `CLOSED`  | Admin: `ClprDeleteChannel` recovery when the peer's close-notification cannot be delivered; not gated on acknowledgements |

`CLOSED` is a terminal state with no outgoing transitions.

`CLOSING` and `DRAINED` reject new local `sendMessage` calls, but continue normal inbound application
dispatch, connector charging, and response generation. `DRAINED` describes this side's outbound Data
Messages, not an empty response queue. See the canonical
[channel status semantics](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md#211-channel-status-transitions).

```protobuf
// Connector state.
message ClprConnector {
  bytes channel_id = 1;
  bytes source_connector_address = 2;
  AccountID connector_contract = 3;   // Authorization contract (system contract)
  AccountID admin = 4;                // Admin account
  uint64 balance = 5;                 // Available funds (tinybars)
  uint64 locked_stake = 6;           // Slashable stake (tinybars)
  uint64 slash_count = 7;            // Cumulative slash events for escalation
}

// Composite keys for K/V stores.
message ClprConnectorKey {
  bytes channel_id = 1;
  bytes source_connector_address = 2;
}

message ClprConnectorIndexKey {
  bytes channel_id = 1;
  bytes source_connector_address = 2;
}
```

## 2.4 Migration from Prototype

The prototype uses `ClprLedgerId` as the key for message queue metadata and ledger configurations. The full
implementation replaces ledger ID-based keying with `channel_id`-based keying (32-byte Channel ID). The
migration path:

1. Schema `V0650ClprSchema` reads all existing prototype state.
2. Existing `ClprLedgerId`-keyed entries are re-indexed under their corresponding `channel_id`.
3. New state stores (`CHANNELS`, `CONNECTORS`, `CONNECTOR_INDEX`) are created empty.
4. The `LEDGER_CONFIGURATION` singleton is created with `chain_id` = `eip155:<contracts.chainId>` and
   `protocol_version` from `clpr.protocolVersion`. The `chain_id` and `protocol_version` are immutable after creation —
   they can never be changed via `ClprUpdateLedgerConfiguration`. Post-upgrade setup replaces a stored `chain_id`
   outside the `eip155` namespace (such as the 0.79 default `hiero:localnet`) with `eip155:<contracts.chainId>` once.
   **Decision:** The prototype state structure was intentionally simplified for early development. The migration
   drops prototype-specific fields that do not map to the cross-platform spec (e.g., `next_ledger_short_id`
   in `ClprLocalLedgerMetadata` becomes unused once Channels have proper 32-byte IDs).

## 2.5 State Size Estimates

|      State      |     Estimated Entry Size     |          Expected Scale           |               Notes                |
|-----------------|------------------------------|-----------------------------------|------------------------------------|
| `CHANNELS`      | ~300 bytes                   | 10s-100s                          | One per active Channel             |
| `CONNECTORS`    | ~200 bytes                   | 100s-1000s per Channel            |                                    |
| `MESSAGE_QUEUE` | variable (payload-dependent) | Up to `maxQueueDepth` per Channel | Entries deleted after ack/response |

---

# 3. Service Implementation

## 3.1 Service Class

```java
package com.hedera.node.app.service.clpr;

/**
 * The CLPR Service interface, extending Hiero's RpcService.
 * Provides cross-ledger protocol message passing.
 */
public interface ClprService extends RpcService {
    String NAME = "ClprService";
}
```

The implementation class `ClprServiceImpl` follows the standard Hiero pattern:

```java
package com.hedera.node.app.service.clpr.impl;

public final class ClprServiceImpl implements ClprService {
    @Inject
    public ClprServiceImpl() {}

    @Override
    public void registerSchemas(@NonNull SchemaRegistry registry) {
        registry.register(new V0650ClprSchema());
    }
}
```

## 3.2 Transaction Handlers

Each HAPI transaction type maps to a `TransactionHandler` implementation. Handlers follow the standard
`preHandle(PreHandleContext)` / `handle(HandleContext)` pattern.

|             Handler Class              |        Transaction Type         |                                                                                                                                          Complexity                                                                                                                                           |
|----------------------------------------|---------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ClprUpdateLedgerConfigurationHandler` | `ClprUpdateLedgerConfiguration` | Medium (admin key check, store config). The handler preserves immutable fields (`chain_id`, `protocol_version`) from the genesis configuration and updates only mutable fields (throttles, endpoints); `service_address` is fixed. Timestamp is set to the consensus time of the transaction. |
| `ClprCreateChannelHandler`             | `ClprCreateChannel`             | Verify the peer proofs, check the derived ID, and store an ACTIVE channel.                                                                                                                                                                                                                    |
| `ClprDeleteChannelHandler`             | `ClprDeleteChannel`             | Low (PENDING → immediate deletion; ACTIVE/PAUSED → graceful drain through CLOSING/DRAINED; DRAINED → CLOSED admin recovery; peer status and acknowledgements complete automatic closure per §2.1.1)                                                                                           |
| `ClprCreateConnectorHandler`           | `ClprCreateConnector`           | Verifies the derived ID, locks the stake, and records the local contract and admin key for this channel.                                                                                                                                                                                      |
| `ClprTopUpConnectorHandler`            | `ClprTopUpConnector`            | Low (balance update)                                                                                                                                                                                                                                                                          |
| `ClprWithdrawConnectorBalanceHandler`  | `ClprWithdrawConnectorBalance`  | Low (balance check + transfer)                                                                                                                                                                                                                                                                |
| `ClprDeleteConnectorHandler`           | `ClprDeleteConnector`           | Medium (in-flight check, fund return)                                                                                                                                                                                                                                                         |
| `ClprSubmitBundleHandler`              | `ClprSubmitBundle`              | **High** (per-endpoint throttle check, verifier call, replay defense, hash chain verify, per-message dispatch, response generation, slashing)                                                                                                                                                 |
| `ClprRedactMessageHandler`             | `ClprRedactMessage`             | Low (payload removal, slot retention)                                                                                                                                                                                                                                                         |

### 3.2.1 Handler Details: ClprSubmitBundleHandler

This is the most complex handler. Its `handle()` method implements the bundle verification algorithm from
cross-platform spec section 4.2:

1. **Verify Channel status.** Reject if `PENDING` or `CLOSED`. **Note:** PAUSED, CLOSING, and DRAINED channels
   accept inbound bundles — syncs continue in both directions. PAUSED rejects bundles containing out-of-order
   responses (nothing is processed, dispatched, or acked); when a bundle arrives with correctly ordered
   responses, the Channel auto-resumes to ACTIVE and processes normally. CLOSING and DRAINED process
   inbound Data Messages normally, including application dispatch, connector charging, and Response
   Message generation. Only new locally originated Data Messages (`sendMessage`) are blocked.
2. **Call verifier contract** via `verifyBundle(proof_bytes)`. On Hiero, verifiers are system contracts invoked
   through the `HandleContext.dispatchChildTransaction()` or a dedicated verifier dispatch mechanism (see
   [section 5](#5-verifier-integration)). If verification fails, charge the submitter and reject.
3. **Bundle size check.** Verify no individual payload exceeds `max_message_payload_bytes`. A bundle with more
   messages than `max_messages_per_bundle` is not rejected: a peer sizes its bundles by the limit it last received
   from us, so a peer that last received a larger limit, such as one advertised before an earlier release lowered it,
   can send larger bundles until our configuration update reaches it. The
   handler handles the first `max_messages_per_bundle` new messages and leaves the rest for a later bundle, as
   described under "Child record budget" in [section 7.3](#73-gasops-limits).
4. **Replay defense.** Verify first message ID equals `received_message_id + 1`, IDs are contiguous and ascending,
   and last message ID equals `ClprQueueMetadata.next_message_id - 1`.
5. **Running hash verification.** Recompute SHA-256 chain from `received_running_hash` and compare against
   `sent_running_hash` from verifier metadata.

> **Clarification (PAUSED vs. Bad Bundle):** Steps 1-5 reject invalid bundles with no Channel state change.
> The Channel remains ACTIVE and will accept valid bundles. Only step 8 (response ordering violation)
> triggers PAUSED status. While PAUSED, bundles containing out-of-order responses are rejected entirely
> (no messages processed, no acks updated). The Channel auto-resumes to ACTIVE when a bundle arrives
> with correctly ordered responses.

6. **Acknowledgement update.** Take the new acknowledgement from `ClprQueueMetadata.received_message_id`. After
   dispatch (step 8), store it in `acked_message_id` and delete the acknowledged Response Messages and Control
   Messages from the outbound queue. If the bundle stops early, both use the acknowledgement for the handled
   messages, which stops before the DATA slot of any reply left for a later bundle (see "Child record budget" in
   [section 7.3](#73-gasops-limits)).
   **Queue state check:** After ack update, check `ClprQueueMetadata.status`. If `CLOSING`, `DRAINED`, or `CLOSED` and
   Channel is `ACTIVE` or `PAUSED`, transition to `CLOSING` (the local `ClprQueueMetadata.status` reflects
   the Channel status). The peer has initiated a close; this side mirrors it.
7. **Lazy config propagation check.** If `channel.last_config_timestamp < current_config.consensus_timestamp`, enqueue a
   ConfigUpdate Control Message containing the current `ClprLedgerConfiguration` on this Channel's outbound
   queue and set `channel.last_config_timestamp = current_config.consensus_timestamp`.
8. **Message dispatch.** For each message in order:
   - **Control Message:** Apply directly (store peer config values from ConfigUpdate).
   - **Data Message (ACTIVE/CLOSING/DRAINED):** Resolve Connector via cross-chain mapping. Charge Connector (execution cost + margin).
     Dispatch to target application (see [section 7](#7-application-dispatch)). Generate Response Message and
     enqueue it.
   - **Response Message:** Verify ordering per spec section 4.5. If response ordering violation detected, set
     Channel to `PAUSED` and reject the entire bundle (no messages processed, no acks updated). When a
     subsequent bundle arrives with correctly ordered responses, auto-resume to ACTIVE and process normally.
9. **Drain check (after dispatch).** Evaluate the latest outbound queue, including responses just
   generated by message dispatch. If Channel is `CLOSING` and no outbound Data Messages with ID greater
   than `acked_message_id` remain, transition Channel to `DRAINED`. Response Messages may remain in flight
   during DRAINED. Transition from `DRAINED` to `CLOSED` only when the peer is `DRAINED` or `CLOSED`
   and all outbound messages, including generated responses, are acknowledged
   (`acked_message_id >= next_message_id - 1`). See canonical spec §4.2 Steps 5a–5b for the lifecycle conditions.
   Canonical §4.2 runs this check as Step 5b, before lazy config propagation (Step 5c) and dispatch (Step 6);
   Hiero runs it after both. One observable difference: a ConfigUpdate enqueued in step 7 must be acknowledged
   before `DRAINED` → `CLOSED`. So when step 7 enqueues a ConfigUpdate while processing a bundle from a peer that
   is already `CLOSED`, the Channel stays `DRAINED` and needs the admin recovery path.
   Tracked in [#28316](https://github.com/hiero-ledger/hiero-consensus-node/issues/28316).

**Failure isolation:** A failure on one message does not stop processing of remaining messages. Each message is
handled independently. Handling can still stop early, before a callback the bundle's records don't fit or past
`max_messages_per_bundle`; that message and the rest are left for a later bundle with no error reply (see "Child
record budget" in [section 7.3](#73-gasops-limits)).

### 3.2.2 sendMessage (System Contract Method)

`sendMessage` is a **system contract method**, not a HAPI transaction handler. Application smart contracts call
it directly from EVM execution context. It implements the message enqueue algorithm from cross-platform spec
section 4.3:

1. Look up Channel by `channel_id`. Reject if status is not `ACTIVE`.
2. **Lazy config propagation check.** If `channel.last_config_timestamp < current_config.consensus_timestamp`, enqueue a
   ConfigUpdate Control Message containing the current `ClprLedgerConfiguration` on this Channel's outbound
   queue and set `channel.last_config_timestamp = current_config.consensus_timestamp`.
3. Look up Connector by `connector_id` on the Channel. Reject if not found.
4. Call `IClprConnectorAuth.authorizeMessage()` on the Connector's authorization contract (see
   [section 6](#6-connector-authorization)). Reject if not authorized.
5. Validate payload size against the destination's `max_message_payload_bytes`. Reject if exceeded.
6. Validate queue depth: `next_message_id - acked_message_id < max_queue_depth`. Reject if full.
7. Construct `ClprMessage` with `connector_id`, `target_application`, `sender` (stamped from calling contract
   address), and `message_data`.
8. Compute `running_hash = SHA-256(sent_running_hash || serialized_payload)`.
9. Store message in queue keyed by `(channel_id, next_message_id)`.
10. Update Channel: `sent_running_hash = running_hash`, `next_message_id += 1`.
11. Return the assigned `messageId` to the calling contract.

### 3.2.3 preHandle Patterns

Most CLPR handlers have minimal `preHandle` work, consistent with Hiero's design principle that `preHandle` only
verifies the payer can pay:

- **Admin transactions** (`UpdateLedgerConfiguration`, `Close`, `Redact`): `preHandle` adds the
  CLPR admin key to the required keys set.
- **Connector admin transactions** (`TopUp`, `Withdraw`, `Deregister`): `preHandle` looks up the Connector and
  adds its admin key to the required keys set.
- **Permissionless transactions** (`CreateChannel`, `SubmitBundle`): `preHandle` is a no-op (payer key
  is the only requirement).

**Note:** `sendMessage` is a system contract method and does not go through `preHandle`.

## 3.3 Query Handlers

|            Handler Class            |            Query Type             |
|-------------------------------------|-----------------------------------|
| `ClprGetLedgerConfigurationHandler` | `ClprGetLedgerConfigurationQuery` |
| `ClprGetQueueDepthHandler`          | `ClprGetQueueDepthQuery`          |
| `ClprGetConnectorHandler`           | `ClprGetConnectorQuery`           |

**Note:** `getChannel` from the cross-platform spec is not exposed as a HAPI query. Channel state is
available via the Mirror Node REST API, which can serve this data more efficiently without consensus node load.

All query handlers are straightforward state reads from the appropriate K/V store or singleton.

## 3.4 Dagger Module

```java
@Module
public interface ClprServiceModule {
    @Binds
    @IntoSet
    Service bindClprService(ClprServiceImpl impl);
}
```

The `ClprServiceImpl` is registered into the Dagger dependency graph and discovered by the `ServicesRegistryImpl`.

## 3.5 Gradle Module Structure

|                 Module                 |                                          Purpose                                           |
|----------------------------------------|--------------------------------------------------------------------------------------------|
| `:hiero-clpr-interledger-service`      | API module: `ClprService` interface, store interfaces, ReadableClprStore/WritableClprStore |
| `:hiero-clpr-interledger-service-impl` | Implementation: `ClprServiceImpl`, all handlers, schema, store implementations             |

---

# 4. Endpoint Implementation

For endpoint module architecture, sync orchestration, proof construction, peer selection, gRPC service
definition, roster auto-population, and misbehavior handling, see the
[CLPR Hiero Endpoint Specification](clpr-hiero-endpoint-spec.md).

This section covers only how the on-ledger CLPR Service interacts with the endpoint module.

## 4.1 Service-to-Endpoint Interaction

The endpoint module submits `ClprSubmitBundle` HAPI transactions to the local node's transaction pipeline
after receiving a peer's `ClprSyncPayload`. From the CLPR Service's perspective, these are ordinary consensus
transactions — the service does not distinguish between bundles submitted by local endpoints and those submitted
by other nodes.

**Config timestamp tracking:** When `ClprUpdateLedgerConfiguration` stores a new configuration, the endpoint
module detects the timestamp mismatch on subsequent state reads and enqueues ConfigUpdate control messages.
The service does not push config changes to the endpoint module — the endpoint module pulls from state.

**Per-endpoint throttle:** The `ClprSubmitBundleHandler` enforces a per-endpoint submission rate limit. Each
registered endpoint (derived from the active consensus roster on Hiero) gets `max_bundles_per_sec / num_endpoints`
of the total bundle submission capacity. The submitter's identity is recovered from the `endpoint_signature` via
ecrecover and matched against the local endpoint registry. Excess submissions are rejected and the submitter is
charged.

---

# 5. Verifier Integration

Per cross-platform spec §3.1 for the `IClprVerifier` interface definition and verification semantics. On Hiero,
verifiers are **system contracts** deployed as EVM contracts with Hiero `AccountID`s, callable from the native
service layer.

## 5.1 Verifier System Contracts

Each verifier is deployed as a Hiero smart contract (EVM contract with a Hiero `AccountID`) implementing the
`IClprVerifier` interface (spec §3.1).

**On Hiero-to-Hiero channels:** The verifier for Hiero proofs (the "HederaProofs-Hiero" verifier) validates
TSS signatures and Merkle paths. This is expected to be the first verifier implementation.

**On Ethereum-to-Hiero channels:** The verifier for Ethereum proofs validates BLS aggregate signatures from
Ethereum's sync committee.

## 5.2 Implementation Fingerprint (Code Hash)

On Hiero, the verifier's implementation fingerprint is computed as the `keccak256` hash of the deployed contract's
EVM bytecode. This matches the EVM `EXTCODEHASH` semantic. During channel registration, the CLPR service computes
the fingerprint by reading the contract's bytecode from the smart contract service state and stores it on the
Channel as an informational field. The verifier is immutable after registration.

## 5.3 Verifier Invocation from Native Service

The CLPR native service invokes verifier contracts via `HandleContext.dispatchChildTransaction()`, constructing a
`ContractCallTransactionBody` targeting the verifier contract's address with the appropriate function selector and
encoded `proof_bytes`. The `verifyBundle`/`verifyConfig`/`verifyMetadata` calls are **read-only with respect to
CLPR state** — the `view` modifier on the Solidity interface is correct (reads storage, does not write during
the call).

However, verifier contracts themselves MAY maintain internal mutable state (e.g., validator set tracking, sync
committee rotation) updated via **separate administrative calls** outside the CLPR interface. For example, an
Ethereum sync committee verifier would have a non-view `updateValidatorSet()` function called periodically by
a governance process. The `view` modifier only applies to the CLPR-facing verification methods, not to the
verifier contract as a whole.

**Alternative approach:** If dispatching to the EVM is too heavyweight for the hot path (`submitBundle`), a
dedicated verifier interface could be defined as a Java SPI (Service Provider Interface) that verifier
implementations register. This would allow native Java verifier implementations that bypass the EVM entirely.
**Decision needed:** The EVM dispatch approach is the default; the SPI approach is an optimization to evaluate
during performance testing.

---

# 6. Connector Authorization

Per cross-platform spec §3.2 for the `IClprConnectorAuth` interface definition and authorization semantics.

## 6.1 Authorization Contracts on Hiero

On Hiero, Connector authorization contracts are **smart contracts** (EVM contracts with Hiero `AccountID`s)
implementing the `IClprConnectorAuth` interface (spec §3.2). The CLPR `sendMessage` system contract invokes
`authorizeOutboundMessage(bytes32,bytes,bytes,bytes)` as a child EVM `CALL` frame on the sending transaction's own
frame stack, with the CLPR system contract as `msg.sender` and a fixed 50,000 gas budget that is not charged to the
caller. The connector thus shares the sending transaction's context: its `tx.origin`, transient storage, and warm
addresses; and, when the sender is an EVM hook, the hook's restrictions (no `DELEGATECALL` or `CALLCODE`). A revert,
halt, or `false` result fails the send with `CLPR_AUTHORIZATION_FAILED`, without failing the rest of the transaction.
The connector may update its own contract state and emit logs during authorization. These changes revert if
authorization, the send, or an enclosing call fails.

## 6.2 Simple Connector Implementations

For the initial Hiero deployment, a reference "pass-through" Connector authorization contract is provided that
approves all messages. More sophisticated implementations (allow-lists, rate limits, payment requirements) can
be deployed by Connector operators.

## 6.3 Connector Fund Custody

Connector balances and locked stakes are held in the CLPR service's state, not in the Connector contract's
account. When a Connector is registered:

1. The `initial_balance` and `stake` amounts in tinybars are transferred from the transaction payer's account
   to the CLPR service's internal accounting.
2. The CLPR service tracks the balance and stake in the `ClprConnector` state entry.
3. When the Connector is charged for message execution, the CLPR service debits the Connector's `balance`.
4. When slashing occurs, the CLPR service debits the Connector's `locked_stake` and credits the submitting
   endpoint's account.

**Implementation note:** Hiero's native token transfer mechanism is used for all fund movements. The CLPR service
calls `HandleContext.dispatchChildTransaction()` with `CryptoTransferTransactionBody` to move tinybars between
accounts and the CLPR service's custody accounting.

---

# 7. Application Dispatch

Per cross-platform spec §3.3 for the `IClprReceiver` interface definition and callback semantics. On Hiero,
the target application is a smart contract.

## 7.1 Dispatch Mechanism

1. The CLPR service constructs a `ContractCallTransactionBody` targeting the `target_application` address with
   the `onClprMessage` function selector and ABI-encoded parameters.
2. The call is dispatched via `HandleContext.dispatchChildTransaction()`.
3. **Gas limit:** The call is executed with a gas limit of `max_gas_per_message` (from the ledger configuration).
4. **Return handling:**
   - If the call succeeds and its ABI-decoded response fits the serialized reply budget, its effects
     commit and a `SUCCESS` Response Message is generated with the returned `responseData`.
   - If the call reverts, an `APPLICATION_ERROR` Response Message is generated with empty response data.
   - If a return is malformed or exceeds the reply budget, Hiero rolls back the application dispatch
     before generating an empty `APPLICATION_ERROR`. This includes contract storage, transfers and
     nested sends; no committed destination effect is reported as execution failure.
5. **State isolation:** The application call runs inside a parent savepoint that is committed only after
   return validation. On rollback, the CLPR service's Connector compensation and response generation
   are retained, and executed gas is still billed. If the minimum reply cannot fit the peer budget,
   execution is skipped before charging the Connector and an empty `APPLICATION_ERROR` preserves
   protocol progress, as described in the Hiero binding's reply-size rules.

## 7.2 Response Delivery

When a Response Message arrives on the source ledger:

1. The CLPR service looks up the original `ClprSendMessage` transaction's `sender` address (the transaction payer).
2. For a fitting serialized reply, the service dispatches the existing
   `onClprResponse(bytes32,uint64,uint8,bytes)` callback to the sender contract, including for a valid
   empty response. The status is the attested destination execution outcome.
3. If the sender is an EOA (externally owned account), the response is recorded in the transaction record but
   no callback is made. The sender polls via mirror node or subscribes to transaction records.

If a legacy or external peer returns a reply above the source's payload limit, the source may accept an
authenticated reply that no longer fits that limit. Its destination effects cannot be undone.
Hiero preserves the attested status and instead calls this application hook without copying the
oversized data into EVM calldata:

```solidity
interface IClprResponseUnavailable {
    /// The destination outcome is known, but its response bytes cannot be delivered locally.
    /// SUCCESS (0) still means committed destination execution, not permission to refund or retry.
    function onClprResponseUnavailable(
        bytes32 channelId,
        uint64 messageId,
        uint8 status
    ) external;
}
```

This hook distinguishes unavailable response bytes from a valid empty response without adding a
wire field, changing status values, or changing the ordinary callback selector. Applications must
implement it to receive unavailable-data notifications. Like ordinary response delivery, it is
best-effort and uses the Connector-funded callback gas allowance. An absent or reverting hook does
not cause a fallback call to `onClprResponse`; the application must reconcile from the attested reply.
In all cases the attested hash, terminal DATA removal, ACK and status-based slashing are preserved.

## 7.3 Gas/Ops Limits

On Hiero, the "gas" budget for application callbacks maps to the EVM gas limit for the child contract call.
`max_gas_per_message` from the ledger configuration is the hard cap. The CLPR service sets this as the gas limit
on the `ContractCallTransactionBody`.

**Throttle interaction:** CLPR bundle processing must respect Hiero's existing operations-per-second throttles.
The `max_messages_per_bundle` configuration must be calibrated so that a full bundle's worth of application
dispatches does not exceed the per-transaction ops limit. This is a configuration tuning concern, not a code
change.

**Child record budget:** Every application callback is a child transaction with its own record, and a callback
can create as many records as a standalone contract call: its own record plus `consensus.handle.maxFollowingRecords`
following records (51 with the defaults). A `ClprSubmitBundle` therefore gets its own following-record limit,
`consensus.handle.maxClprSubmitBundleFollowingRecords` (default `890`), while other transactions keep
`consensus.handle.maxFollowingRecords` (default `50`). The node uses at least `consensus.handle.maxFollowingRecords` and
at most the time between transactions, the smaller of `scheduling.consTimeSeparationNanos` and the platform's 1000
nanos, less the transaction offset fixed at startup (`scheduling.reservedSystemTxnNanos +
consensus.handle.maxPrecedingRecords + 1`) and 1 (895 with the defaults), so a bundle's last following record comes
before the time the next transaction reserves for system transactions and its preceding records.

An EVM verifier call and each `onClprMessage` / `onClprResponse` callback run in a savepoint capped at 51 records, so
none of them can use more records than a standalone contract call. Right before dispatching a callback, the handler
checks the records left. If fewer than 51 remain, it stops: it commits the messages it has handled and leaves the rest
for a later bundle, with no error reply. `received_message_id` and the received running hash stop at the last handled
message, so the peer's next bundle resumes from the first unhandled one. Messages that dispatch no callback (a control
message, a DATA message whose Connector is missing or underfunded, or a reply with no callback) never wait for records.
The first message is always handled, so every bundle moves the channel. A reply left for a later bundle keeps its DATA
slot queued and unacknowledged, and a `DRAINED` channel does not close in a bundle that stopped early. If that reply
would have freed queue room that the handled messages' replies used, the queue depth exceeds `2 × max_queue_depth` by at
most the slots the reply would acknowledge, until a later bundle handles the reply; meanwhile the handler accepts no
message that needs a reply unless its acknowledgements make room. A bundle with more new messages than
`max_messages_per_bundle` stops early the same way after that many messages. Before dispatching, the handler also counts
the callbacks that fit in the records left after verification (at least one), dispatches no more than that, and shares
the callback gas among at most that many, so a larger `max_messages_per_bundle` delivers the extra messages in later
bundles rather than giving each callback too little gas. If a bundle's following records leave no time for a due
scheduled transaction after it, that transaction runs after the next user transaction instead.

The bundled `max_messages_per_bundle = 17` fits this budget when verification creates few records: 17 callbacks of 51
records each use 867 of the 890 records, which leaves 23. The verifier call may itself use up to 51 records, so a
verifier that creates more than 23 leaves the last callbacks for the next bundle, which stops early as described above.
Each callback's equal share of the effective gas limit per transaction (`contracts.maxGasPerTransaction`, 15,000,000 by
default) is then at most about 880,000 gas. A network that already advertises a larger `max_messages_per_bundle` keeps
it, because advertised delivery limits never shrink; a bundle with more messages than fit the budget stops early and the
next bundle resumes it. Each network's upgrade file
(`hedera-node/configuration/<network>/upgrade/clprLedgerConfiguration.json`) carries the bundled throttles, and an
upgrade applies only the ones that differ and may change, so it never lowers an advertised delivery limit. A peer that
still sizes its bundles by a larger limit we advertised on an earlier release keeps sending bundles sized for that limit
until our configuration update reaches it; each of those delivers `max_messages_per_bundle` messages, and the update is
enqueued when the first of them is handled.

---

# 8. Security Model

For cross-platform security properties (reentrancy patterns, queue monopolization principles, threat model),
see cross-platform spec §8. This section covers Hiero-specific security mechanisms.

## 8.1 Permissioned Endpoints

On Hiero, all CLPR endpoints are consensus nodes governed by the Hedera council (on mainnet) or the network
operator (on testnets and HashSpheres). This provides strong Sybil resistance without requiring endpoint bonds.

**Implication:** The `registerEndpoint` and `deregisterEndpoint` pseudo-APIs from spec §6.5 are not implemented
on Hiero. Endpoint set changes are automatic, driven by roster changes.

**Future consideration:** If Hiero moves to permissionless node operation, CLPR endpoint bonds would need to be
added. This is a future enhancement, not a launch requirement.

## 8.2 CLPR Admin Key

The CLPR admin key is the trust anchor for all administrative operations on Hiero. It controls:

- Updating the ledger configuration (throttles, service_address, endpoints)
- Closing Channels (from ACTIVE or PAUSED status)
- Redacting messages from the outbound queue

On Hedera mainnet, this key is controlled by the governing council. On HashSpheres, it is controlled by the
network operator.

**Implementation:** The CLPR admin key is stored as a `Key` in the CLPR service's state (singleton). It is
initialized during genesis or CLPR feature activation. It can be updated via a privileged transaction (similar
to how other system keys are managed).

## 8.3 ABFT Guarantees

Hiero state proofs leverage TSS (Threshold Signature Scheme) signatures from the active validator set. When
both participating ledgers are Hiero networks with ABFT finality, CLPR inherits ABFT properties: no reorg risk,
and a single honest endpoint per ledger is sufficient for correct operation.

## 8.4 Reentrancy

Per cross-platform spec §8.5 for the reentrancy threat model. On Hiero, the EVM-to-native boundary prevents
synchronous reentrancy: application callbacks run in a child transaction context and cannot call back into the
CLPR service's native handler code. No explicit reentrancy guard is needed. An application could submit a new
CLPR transaction via the HAPI gRPC interface, but that goes through consensus as a separate transaction.

## 8.5 Queue Monopolization Mitigation

Per cross-platform spec §8.9 for the queue monopolization threat model. Hiero-specific parameters:

1. **Per-Connector queue quota:** 50% of `max_queue_depth` (`clpr.connectorQueueQuotaPct`).
2. **Fee escalation threshold:** 75% queue capacity (`clpr.queueFeeEscalationThresholdPct`), with linear
   fee increase for `ClprSendMessage` beyond this point.

These parameters are configurable via the CLPR config properties (see [section 9](#9-configuration)).

---

# 9. Configuration

## 9.1 Configuration Properties (clpr.properties)

Cross-platform configuration parameters (throttles, queue limits, message sizes) are defined in cross-platform
spec §7. These are node-local or network-wide configuration properties managed through Hiero's standard config
system (property files / dynamic config).

**Hiero-specific properties** (no cross-platform equivalent):

|               Property                |       Type        |                  Default                   |                                                    Description                                                     |
|---------------------------------------|-------------------|--------------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `clpr.enabled`                        | `boolean`         | `false`                                    | Master enable switch. When false, CLPR transactions return `CLPR_NOT_ENABLED`; CLPR system contracts are inert.    |
| `clpr.protocolVersion`                | `int`             | `1`                                        | CLPR protocol version. Set at genesis; immutable thereafter. Populates `ClprLedgerConfiguration.protocol_version`. |
| `clpr.ledgerConfigurationFile`        | `String`          | `data/config/clprLedgerConfiguration.json` | Node-local file whose throttles seed `ClprLedgerConfiguration.throttles` at genesis.                               |
| `clpr.upgradeLedgerConfigurationFile` | `String`          | `clprLedgerConfiguration.json`             | File in `networkAdmin.upgradeSysFilesLoc` whose throttles are applied at each upgrade.                             |
| `clpr.defaultSyncsPerSec`             | `int`             | `1`                                        | Conservative default sync rate per endpoint when peer's `max_syncs_per_sec` is not yet known.                      |
| `clpr.endpointPort`                   | `int`             | `50212`                                    | Port for the `ClprEndpointService` gRPC server.                                                                    |
| `clpr.maxBundlesPerSec`               | `int`             | `100`                                      | Total bundle submission capacity per second. Divided among registered endpoints.                                   |
| `clpr.minConnectorStake`              | `long` (tinybars) | TBD                                        | Minimum Connector stake requirement.                                                                               |
| `clpr.minConnectorBalance`            | `long` (tinybars) | TBD                                        | Minimum Connector initial balance.                                                                                 |
| `clpr.connectorQueueQuotaPct`         | `int`             | `50`                                       | Maximum percentage of queue depth a single Connector can occupy.                                                   |
| `clpr.queueFeeEscalationThresholdPct` | `int`             | `75`                                       | Queue fill percentage at which fee escalation begins.                                                              |
| `clpr.slashBaseAmount`                | `long` (tinybars) | TBD                                        | Base slash amount for first offense.                                                                               |
| `clpr.slashEscalationMultiplier`      | `double`          | `2.0`                                      | Multiplier applied to slash amount for each subsequent offense.                                                    |
| `clpr.slashBanThreshold`              | `int`             | `3`                                        | Number of slashes before a Connector is banned.                                                                    |

**Hiero defaults for cross-platform parameters** (spec §7):

The throttles are not configuration properties. They are seeded at genesis from a `ClprLedgerConfiguration`
file in protobuf JSON that may set only `throttles` (`clpr.ledgerConfigurationFile`, falling back to the bundled
classpath resource `clpr/clprLedgerConfiguration.json`), and a changed copy of the file in
`networkAdmin.upgradeSysFilesLoc` is applied at upgrade with a synthetic `ClprUpdateLedgerConfiguration`, the same
way `throttles.json` is applied. The bundled defaults are:

|       Spec Parameter        |                        Hiero Default                         |
|-----------------------------|--------------------------------------------------------------|
| `max_queue_depth`           | `10000`                                                      |
| `max_message_payload_bytes` | `65536`                                                      |
| `max_messages_per_bundle`   | `17`                                                         |
| `max_gas_per_message`       | `15000000` (capped at the effective max gas per transaction) |
| `max_sync_bytes`            | `4194304`                                                    |

## 9.2 Relationship Between Config and State

- **Config properties** (`clpr.properties`) control node behavior: sync frequency, port, feature flag, economic
  parameters (slash amounts, minimums).
- **State configuration** (`ClprLedgerConfiguration`) controls protocol behavior: throttles, verifier endorsements,
  chain identity. These are the parameters that peers see and enforce.

Some parameters appear in both (e.g., `maxQueueDepth`, `maxMessagePayloadBytes`). The on-ledger values are
authoritative for cross-ledger purposes. The `chain_id` and `protocol_version` are set at genesis — `chain_id` is
the CAIP-2 ID `eip155:<contracts.chainId>` (the HIP-26 EVM chain ID), `protocol_version` is `clpr.protocolVersion` —
and are immutable thereafter. The mutable
fields (throttles, endpoints) can be updated via `ClprUpdateLedgerConfiguration`. `service_address` is fixed to
the CLPR system contract address (the value this ledger's endpoint manifest carries, which peers verify it
against); an update may restate it or omit it, and any other value is rejected.

---

# 10. Fee Schedule

## 10.1 Fee Model

CLPR transactions follow Hiero's standard fee model: each transaction is charged based on the
`ServiceFeeCalculator` registered for its type. Fees are paid in HBAR (tinybars) by the transaction payer.

## 10.2 Fee Calculators

Each handler registers a `ServiceFeeCalculator`:

|           Transaction           |                          Fee Basis                          |                                                  Notes                                                  |
|---------------------------------|-------------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| `ClprUpdateLedgerConfiguration` | Fixed base                                                  | Admin operation; relatively rare. Config propagation is lazy, so no per-Channel enqueue at update time. |
| `ClprCreateChannel`             | Base fee, verifier gas and stored channel bytes             | Creates an ACTIVE channel                                                                               |
| `ClprUpdateEndpointRoster`      | Fixed base + verification cost                              |                                                                                                         |
| `ClprDeleteChannel`             | Fixed base                                                  | Low; transition to CLOSING                                                                              |
| `ClprCreateConnector`           | Fixed base                                                  |                                                                                                         |
| `ClprTopUpConnector`            | Fixed base                                                  |                                                                                                         |
| `ClprWithdrawConnectorBalance`  | Fixed base                                                  |                                                                                                         |
| `ClprDeleteConnector`           | Fixed base                                                  |                                                                                                         |
| `ClprSendMessage`               | Fixed base + per-byte payload cost + queue depth escalation | Primary user-facing fee                                                                                 |
| `ClprSubmitBundle`              | Fixed base + per-message processing cost                    | Typically paid by endpoint node; reimbursed by Connector margin                                         |
| `ClprRedactMessage`             | Fixed base                                                  | Admin operation                                                                                         |

## 10.3 Connector Margin and Endpoint Reimbursement

The Connector margin that reimburses the submitting endpoint on the destination ledger is calculated as:

```
margin = actual_gas_used * gas_price + base_endpoint_fee
```

Where:
- `actual_gas_used` is the gas consumed by the application dispatch.
- `gas_price` is the current Hiero gas price.
- `base_endpoint_fee` is a fixed per-message reimbursement for the endpoint's transaction submission cost.

This margin is charged to the Connector's `balance` and credited to the submitting endpoint's account.

---

# 11. Platform-Specific Gaps and Decisions

This section documents areas where the cross-platform spec leaves decisions to the platform, and the
Hiero-specific choices made.

## 11.1 Endpoint Management

**Spec says:** Section 6.5 states that endpoint registration is needed on permissionless chains but not on
Hiero where "consensus nodes are the endpoints."

**Hiero decision:** No `registerEndpoint` or `deregisterEndpoint` transactions. Endpoints are derived
automatically from the active roster. Peer endpoints are learned from the peer ledger's endpoint manifest, cached
on the Channel (`Channel.endpoint_manifest`).

## 11.2 Endpoint Bond

**Spec says:** Section 2.3 defines an endpoint bond for permissionless chains. Section 3.1.2 of the design doc
notes that "no separate CLPR-specific bond is required because Hedera consensus nodes are permissioned."

**Hiero decision:** No endpoint bond in the initial implementation. Misbehavior is enforced through governance.
This may change if Hiero moves to permissionless node operation.

## 11.3 Service Address

**Spec says:** The `service_address` in `ClprLedgerConfiguration` is "a well-known constant on Hiero where the
CLPR Service is native."

**Hiero decision:** The service address is a fixed constant `0x0000000000000000000000000000CLPR` (20 bytes,
TBD exact value). This is analogous to how other Hiero system entities have well-known entity numbers
(e.g., `0.0.1` for the address book). The exact entity number will be assigned during implementation.

## 11.4 Verifier Implementation Fingerprint

**Spec says:** The fingerprint is "whatever mechanism that platform provides to verify deployed program code
against a known hash."

**Hiero decision:** `keccak256` of the deployed EVM bytecode, matching EVM `EXTCODEHASH` semantics. This works
because Hiero verifiers are deployed as EVM smart contracts.

## 11.5 Signature Verification

The local verifier authenticates the peer configuration during channel opening. The handler derives the channel ID from both endpoint identities and the agreed salt.

- **Endpoint signature:** Signed payload is `keccak256(channel_id || proof_bytes)`. The signer's public key
  is recovered via ecrecover and matched against `ecdsa_signing_key` entries in the Channel's endpoint roster.
- **Local misbehavior detection:** Uses the same ecrecover mechanism on the `endpoint_signature` for attribution during local frequency tracking.

## 11.6 Minimum Connector Bond

**Spec says:** Section 4.6 requires platforms to define minimum Connector bond requirements to maintain the
stake-to-exposure invariant.

**Hiero decision:** The minimum stake is configurable via `clpr.minConnectorStake`. The initial value will be
determined through economic modeling based on:
- Maximum per-message execution cost (gas * gas_price)
- Maximum queue depth (worst-case in-flight messages)
- Required coverage ratio (stake must cover worst-case endpoint losses)

This is an **open economic design parameter** that must be quantified before production deployment.

## 11.7 Slashing Schedule

**Spec says:** Section 4.6 states "Platform-specific specifications MUST define the slashing schedule."

**Hiero decision:** Escalating slashes:
1. First offense: `clpr.slashBaseAmount` deducted from `locked_stake`.
2. Each subsequent offense: previous slash amount * `clpr.slashEscalationMultiplier`.
3. After `clpr.slashBanThreshold` offenses: Connector is banned from the Channel and remaining stake forfeited.

Slash proceeds go to the endpoint that submitted the bundle containing the relevant message.

## 11.8 Application Callback Model

**Spec says:** Section 6.5 (Application Delivery) requires platforms to define the callback interface, gas budget,
return value convention, and sync/async model.

**Hiero decision:**
- **Callback interface:** `IClprReceiver` Solidity interface (see section 7.1).
- **Gas budget:** `max_gas_per_message` from ledger configuration.
- **Return value:** Solidity `returns (bytes memory)` for response data; revert for application error.
- **Execution model:** Synchronous within the bundle transaction. The application callback completes before
the next message in the bundle is processed.

## 11.9 Prototype Compatibility

The existing prototype on the `20111-clpr-prototype` branch defines a simpler model with:
- `adoptPeerConfiguration` instead of `createChannel`
- `processSyncResult` instead of `submitBundle`
- `sync` as a HAPI query instead of a separate gRPC service
- `ClprLedgerId` instead of 32-byte Channel IDs
- No Connector model
- No Control Messages

The full implementation replaces the prototype entirely. The migration schema (`V0650ClprSchema`) handles
converting any prototype state that exists on testnets.

---

# 12. Inconsistencies and Findings

After reviewing both source documents against this implementation spec, the following inconsistencies, ambiguities,
and Hiero-specific concerns were identified.

## 12.1 Cross-Platform Spec Issues

### F-1: Control Messages Missing from Prototype State Protos

The cross-platform spec defines `ConfigUpdate` as a control message type in the `ClprControlMessage` oneof
(part of the `ClprMessagePayload` oneof). The existing prototype's `clpr_message_queue.proto` does not include a
`ClprControlMessage` variant in the `ClprMessagePayload` oneof. This must be added.

**Action:** Add `ClprControlMessage control = 3` to `ClprMessagePayload` in the state proto.

### F-2: Connector Fields Missing from Prototype Data Message

The cross-platform spec's `ClprMessage` includes `connector_id`, `target_application`, and `sender`. The
prototype's `ClprMessage` only has `message_data`. The full fields must be added.

**Action:** Extend the `ClprMessage` state proto to include all fields from the cross-platform spec.

### F-3: ClprMessageReplyStatus Missing from Prototype

The prototype's `ClprMessageReply` has no status field. The canonical spec defines `ClprMessageReplyStatus`
with four values (`SUCCESS`, `APPLICATION_ERROR`, `CONNECTOR_NOT_FOUND`, `CONNECTOR_UNDERFUNDED`).
`SUCCESS` is the zero value — there is no unspecified sentinel. Graceful close does not introduce a
separate reply status: inbound Data Messages are dispatched normally in CLOSING and DRAINED.

**Action:** Add the `ClprMessageReplyStatus` enum and the `status` field to `ClprMessageReply`.

### F-4: Channel ID derivation

Both parties derive the same ID from their chain IDs, service addresses, verifier addresses, and a shared salt. See [Opening a channel](README.md#opening-a-channel).

### F-5: Response Message to Non-Contract Senders

The cross-platform spec assumes applications receive response callbacks. On Hiero, if the original sender is an
EOA (not a contract), there is no way to "call" it with a response. The spec does not address this case.

**Resolution:** This spec defines that EOA senders receive responses via transaction records only (see
section 7.3). The response is recorded but no callback is made.

### F-6: Verifier as System Contract vs. Native Code

The cross-platform spec describes verifiers as "contracts" generically. On Hiero, calling an EVM contract from
a native service handler is possible but has performance implications for the hot path (`submitBundle` processes
every incoming bundle through the verifier). If the verifier is a Java implementation accessed via SPI, performance
would be significantly better.

**Resolution:** Start with EVM contract verifiers for cross-platform consistency. Evaluate native Java verifier
SPI as a performance optimization (see section 5.3). This is a **key architectural decision** that affects
performance of the entire CLPR pipeline.

### F-7: Message Queue Keying Mismatch

The prototype uses `ClprLedgerId` (a simple byte array ledger identifier) as the key for message queue metadata.
The cross-platform spec uses `channel_id` (arbitrary 32-byte identifier). Multiple Channels can exist to the
same peer ledger, so ledger ID is insufficient as a key.

**Action:** Migrate all queue-related state from `ClprLedgerId`-keyed to `channel_id`-keyed.

## 12.2 Design Document vs. Cross-Platform Spec Inconsistencies

### F-8: Response Ordering Recovery

**Resolved.** A response ordering violation transitions the Channel to PAUSED. PAUSED auto-recovers when the
next bundle contains correctly ordered responses (if admin hasn't closed). Admin may close a PAUSED Channel
(`deleteChannel` transitions to CLOSING); the Channel drains once the peer fixes the ordering. If the
peer never fixes the ordering, the Channel stays PAUSED (or CLOSING) indefinitely.

### F-9: Queue Metadata Naming

The prototype uses `sent_message_id` in `ClprMessageQueueMetadata`, but the cross-platform spec uses
`next_message_id` (one past the last sent). The prototype also lacks `acked_message_id` entirely.

**Action:** Align to the cross-platform spec naming. Add `acked_message_id`.

## 12.3 Hiero-Specific Concerns

### F-10: Transaction Size for submitBundle

A `ClprSubmitBundle` transaction carries the full `proof_bytes` from the peer. With `max_messages_per_bundle = 100`
and `max_message_payload_bytes = 16384`, a single bundle could carry up to ~1.6 MB of message payloads plus proof
overhead. This exceeds Hiero's current maximum transaction size (6 KB default, configurable up to ~1 MB).

**Action:** Either:
(a) Increase the max transaction size for CLPR bundle transactions (special-cased throttle), or
(b) Keep `max_messages_per_bundle` low enough that bundles fit within existing limits, or
(c) Implement bundle chunking (split large bundles across multiple transactions).

**Recommendation:** Option (b) for initial implementation. Set `max_messages_per_bundle` conservatively (e.g., 10)
and calibrate based on average payload sizes.

### F-11: Throttle Interaction

CLPR `submitBundle` executes multiple application dispatches within a single transaction. Each dispatch consumes
gas/ops. Hiero's existing per-transaction and per-second throttles must accommodate this multiplied workload.

**Action:** Define CLPR-specific throttle categories that account for the multiplied execution within bundle
transactions. Coordinate with the throttle team.

### F-12: State Proof Availability

The endpoint must construct state proofs over the Merkle tree, including TSS signatures. State proofs are currently
produced by block nodes, not consensus nodes directly. The endpoint code needs access to recent state proofs.

**Action:** Determine whether endpoints construct proofs directly from the consensus node's local state tree
(with TSS signing coordination) or whether they request pre-built proofs from block nodes. This is a dependency
on the TSS/block node infrastructure.

### F-13: Multiple Verifier Calls per Bundle

The `submitBundle` handler calls the verifier once for the entire bundle, not once per message. This is correct
per the spec, but the verifier call is an EVM execution that could be expensive. If the verifier processes a
large proof (e.g., multiple Merkle paths for 100 messages), the gas cost of the verifier call itself may be
substantial.

**Action:** Benchmark verifier gas costs with realistic proof sizes. Set `max_messages_per_bundle` accordingly.

### F-14: Cross-Service State Access

The CLPR service needs to read the active roster from the roster service to auto-populate endpoints. This is a
cross-service state read, which is supported via `ReadableStoreFactory` in handler code, but the roster change
notification mechanism needs to be defined.

**Action:** Define how roster changes trigger endpoint updates. Options:
(a) Check roster hash on every sync tick and reconcile, or
(b) Subscribe to roster change events from the platform, or
(c) Check roster on CLPR service initialization and on `submitBundle` handling.

**Recommendation:** Option (a) for simplicity: the endpoint sync loop checks the current roster hash against
the stored `ClprLocalLedgerMetadata.roster_hash` and regenerates the endpoint set if it has changed.
