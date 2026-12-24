# CLPR Verifier (Hiero)

> Prereq: `clpr-service-spec.md` §3.1 (`IClprVerifier` interface) and §4.2
> (Bundle Verification Algorithm). This doc covers how verifier resolution and dispatch
> work in Hiero — i.e. how `ClprSubmitBundleHandler` actually calls a verifier contract.

A verifier is a per-source-ledger EVM contract or native system contract adapter. Hiero
always delegates proof verification through `EvmClprVerifier`, for deployed verifiers and
built-ins alike. For first-party proof systems, the CLPR Hiero TSS verifier (`0x16e`), Besu
QBFT verifier (`0x16f`), Ethereum sync-committee verifier (`0x171`) and Canton verifier
(`0x173`), the EVM-facing method dispatches into native system-contract logic that
understands that source ledger's proof scheme. (The Sei CometBFT system contract at `0x170`
exists but halts every call with `NOT_SUPPORTED`.) Because every verifier is an EVM call,
consensus verification (`verifyBundle`) and local prevalidation of inbound bundles
(`verifyBundleLocally`, a `ContractCallLocal`) share one code path.

All classes live under
`hedera-node/hedera-clpr-service-impl/src/main/java/com/hedera/node/app/service/clpr/impl/verifier/`.

## Types

### `ClprVerifier` (interface)

```java
ClprLedgerConfiguration verifyConfig(Bytes proofBytes, Context ctx);
ClprBundleContent verifyBundle(Bytes bundlePayload, Context ctx);
```

Both throw on verification failure. `Context` carries the `ContractID` of the verifier and
the gas budget. `ClprBundleContent` is the proto returned (queue metadata + decoded
messages).

### `ClprVerifiers`

The one injected entry point to a channel's verifier contract:

- `createVerifier(ContractID)` returns a new `EvmClprVerifier` bound to the `ContractID` the
  channel names, without reading state, so verification calls the contract the channel was
  created with. Bundle submission, local prevalidation and channel creation all use it.
- `resolveIdentity(ContractID, ReadableAccountStore, SmartContractServiceApi)` returns the
  contract's `VerifierIdentity`. Only `ClprCreateChannelHandler` needs it, once, to derive
  the channel ID and record the fingerprint.

Both throw `CLPR_INVALID_VERIFIER_CONTRACT` when the `ContractID` has neither a contract
number nor an EVM address.

### `VerifierIdentity` and `BuiltinVerifierIdentity`

Both live in the CLPR API module (`com.hedera.node.app.service.clpr`). A `VerifierIdentity`
gives:

- `evmAddress()`: the 20-byte address the channel ID binds. A built-in's is the long-zero
  form of its number. A deployed contract's is its account's EVM alias, or else the long-zero
  form of its number, so every way of naming the contract gives the same channel ID.
- `fingerprint()`: the informational hash stored on the channel. A built-in's is
  `keccak256("hiero.clpr.builtin-verifier/" + identityName)`. A deployed contract's is
  keccak256 of its bytecode, which the contract service stores under the contract's numeric
  ID, so `resolveIdentity` reads it with that ID whatever form the channel names (32 zero
  bytes if there is none).
- `displayName()`: used in diagnostics.

The `BuiltinVerifierIdentity` enum is the only list of built-in verifiers:

|         Constant          |          Address          |       Identity name       |
|---------------------------|---------------------------|---------------------------|
| `HIERO_TSS`               | `0x16e` (the CLPR router) | `hiero-tss`               |
| `BESU_QBFT`               | `0x16f`                   | `besu-qbft`               |
| `ETHEREUM_SYNC_COMMITTEE` | `0x171`                   | `ethereum-sync-committee` |
| `CANTON`                  | `0x173`                   | `canton`                  |

`ProcessorModule` pairs each constant with its system contract and registers the contract at
the constant's `evmAddress()`; it throws if two system contracts would share an address.
The identity names are permanent: renaming a constant or its display name leaves its
fingerprint unchanged. `matches(ContractID)` compares the contract number or the full 20-byte
address and ignores the shard and realm. The Sei system contract at `0x170` is not a built-in:
it halts every call with `NOT_SUPPORTED`, so it has no `BuiltinVerifierIdentity` constant and
`ProcessorModule` registers it on its own. Like any other address without a smart-contract
account, it is rejected as a verifier. Any other contract must have a smart-contract account.

### `EvmClprVerifier`

Dispatches each `verifyXxx` call to the deployed EVM contract via a
`ContractCallTransactionBody` step-dispatch — the standard "internal contract call"
mechanism used elsewhere in `hedera-app`. The verifier entry points are
`verifyConfig(bytes,bytes32,bytes)` and `verifyBundle(bytes,bytes,bytes)`.
The [return ABI below](#verifier-abi-returns) applies to system contracts and deployed
verifiers.

Gas budget split:
- `clpr.verifierGasLimit` — gas allowed for the `verifyBundle` / `verifyConfig` call
itself; it must cover the EIP-7623 calldata floor of the call's input (~40 gas per byte
of proof data).
- `ClprThrottles.maxGasPerMessage` — the per-Channel throttle (from
`LEDGER_CONFIGURATION`, spec §1.1 / §6.0) that `ClprSubmitBundleHandler` allocates for
*each* application-message dispatch (downstream of verification). Don't confuse the
two. (This replaced the former `clpr.appDispatchGasLimit` node-config field, #129.)

### CLPR system precompile (`0x16e`)

The Hiero TSS system verifier uses the same inputs and return tuples as
`EvmClprVerifier`. The configuration call verifies the proof with the ledger ID
carried in the config's initial trust anchor. The bundle call uses the channel's
current trust anchor to verify the block-root signature and checks the Merkle paths
for the bundle data against that root. The TSS signature carries the hinTS
verification key and a WRAPS proof binding that key to the ledger ID. Both calls
return the ABI tuples described below.

Implementations: `VerifyBundleCall`, `VerifyConfigCall`, and `ClprProofExtraction` under
`hedera-node/hedera-smart-contract-service-impl/.../systemcontracts/clpr/verify/`.

## Sei / CometBFT source proofs

The Sei verifier adapter at `0x170` declares the shared CLPR verifier ABI. The
system contract currently rejects calls with `NOT_SUPPORTED`. The underlying
configuration verifier derives the initial `SeiTrustAnchor` from the config payload.
The bundle verifier checks the queue metadata against the state proof and
reconciles any trust-anchor rotation.

### Payloads

The wire types are defined in
`hapi/.../proto/services/state/clpr/clpr_sei_ledger_configuration_payload.proto`.

`ClprSeiLedgerConfigurationPayload` contains:

- `initial_validator_set` — the CometBFT validator set used to seed the initial
  `SeiTrustAnchor`.
- `initial_validator_set_height` — the latest height that the initial validator
  set can verify.
- `ledger_configuration` — the CLPR configuration read from the Sei CLPR service
  contract.

`ClprSeiBundlePayload` contains:

- `state_proof` — one signed CometBFT header plus ICS-23 proofs for the five queue
  metadata storage slots.
- `bundle_content` — verbatim PBJ-encoded `ClprBundleContent` bytes.
- `next_validator_set` — optional rotation evidence. It is required when
  `header.next_validators_hash` differs from the current trust-anchor validator-set
  hash.
- `prior_validator_set_updates` — an ordered chain of signed-header and next-set
  pairs used to advance an older trust anchor before verifying `state_proof`.

`SeiTrustAnchor` is the verifier-owned channel state stored in
`Channel.trust_anchor`. It carries the Sei `chain_id`, the latest height the set
can verify, the trusted validator set, and the CLPR service contract EVM address. The
verifier derives the initial trust anchor from the config payload during `verifyConfig`
and may emit a successor anchor during `verifyBundle`. Its opaque 40-byte identifier is
the validator-set hash followed by the height as an eight-byte big-endian integer:

```text
validator_set_hash || height
```

### State-Proof Rule

For a Sei source ledger, a state proof is based on a single CometBFT signed header
plus ICS-23 state proofs. It does **not** need a chain of `N` later block headers as a
confirmation-depth rule. CometBFT finality comes from a commit signed by more than two
thirds of the trusted validator voting power for that block.

The important qualifier is "trusted". A verifier must not accept a latest header just
because the payload carries a validator set and enough signatures from that same set.
The header is acceptable only when the verifier's current trust anchor authenticates it:

1. Hash the current `SeiTrustAnchor.validator_set`.
2. Require it to equal `signed_header.header.validators_hash`.
3. Recompute the header hash; this is the `BlockID.hash` used in precommit sign bytes.
4. Use the compact commit's `signers_bits` to map each signature to the corresponding
   trusted validator, then verify enough commit signatures from the current trusted set.
5. Verify the ICS-23 multistore and IAVL storage proofs against the header `app_hash`.

The `SeiStateProof` uses the CometBFT app-hash lag: storage values at state height `H`
are proven against the signed header at height `H + 1`, because that header's
`app_hash` commits the application state after executing height `H`.

### Header Hash, Validator Hash, and Precommit Bytes

`SeiHashing` contains the CometBFT-specific hashing and signature byte construction used
by the verifier. These bytes are separate from ICS-23/IAVL hashing, which lives in
`SeiIcs23` and `SeiMerkle`.

The verifier authenticates the signed header in three related steps:

1. `validatorSetHash(validator_set)` computes the CometBFT validator-set hash. The
   trusted set is encoded as `SimpleValidator{pub_key{ed25519}, voting_power}` leaves
   in canonical validator order, then hashed with the Tendermint simple Merkle tree. The
   result must equal `signed_header.header.validators_hash`.
2. `headerHash(header)` computes the CometBFT block hash. It is the Tendermint simple
   Merkle root over the 14 canonical header fields, including `chain_id`, `height`,
   `time`, `last_block_id`, `validators_hash`, `next_validators_hash`, and `app_hash`.
   This recomputed hash becomes `BlockID.hash`.
3. Each commit signature is verified against `precommitSignBytes(...)`, not against the
   raw header bytes. A precommit is the canonical vote a validator signed during
   CometBFT consensus.

The canonical precommit vote bytes are:

```text
protoio.MarshalDelimited(
  CanonicalVote{
    type: PRECOMMIT,
    height: signed_header.header.height,
    round: compact_commit.round,
    block_id: {
      hash: headerHash(signed_header.header),
      part_set_header: {
        total: compact_commit.part_set_total,
        hash: compact_commit.part_set_hash
      }
    },
    timestamp: commit_signature.timestamp,
    chain_id: signed_header.header.chain_id
  }
)
```

Important consequences:

- The commit signature is over the canonical precommit vote bytes, not over the raw
  block header.
- `BlockID.hash` is reconstructed from the header, so it does not need to be carried in
  the payload.
- `part_set_total` and `part_set_hash` are still required because they are part of the
  signed `BlockID` and are not reconstructable from the header alone.
- Every validator can sign a different byte string for the same block because the
  `timestamp` comes from that validator's own `CommitSig`.
- The validator address is derived as the first 20 bytes of `SHA256(ed25519_pub_key)`;
  the payload does not need to carry `validator_address` per signature because
  `signers_bits` maps signatures to trusted validator-set entries.

The storage proofs are two-layer ICS-23 membership proofs:

1. A Tendermint multistore proof checks `store_key == "evm"` and proves the Sei EVM
   module store root against the signed header `app_hash`.
2. One IAVL proof per storage slot proves
   `0x03 || serviceAddress || slot` to a 32-byte value against that EVM store root.

The `iavl_proof` field is not a concatenation of custom proof fragments. It is the raw
protobuf serialization of an ICS-23 `CommitmentProof`. The verifier parses that byte
array, requires the `exist` variant, and evaluates its `ExistenceProof`:

```text
ExistenceProof {
  key,
  value,
  leaf,
  path[]  // repeated InnerOp from leaf toward the IAVL root
}
```

For the leaf, the verifier checks the proof key/value match the storage entry and
computes the ICS-23 leaf hash. For IAVL this uses SHA-256 with the proof's configured
leaf prefix, the varint-length-delimited key, and the SHA-256 prehash of the value. Then
the verifier walks each `InnerOp` in `path`:

```text
node = leaf_hash
for op in path:
  node = SHA256(op.prefix || node || op.suffix)
```

The final `node` must equal the EVM module store root proven by the multistore proof.
A real proof may have many `path` entries; for example, 29 entries means 29 IAVL inner
hashing steps from the storage leaf up to the EVM store root, not 29 separate proofs.

For `verifyConfig`, exactly one storage proof is expected: the CLPR service-address
configuration slot. For `verifyBundle`, the five Channel slots are required: packed
status/next-message ID, packed received-message ID, sent running hash, received running
hash, and endpoint-manifest version. Message-bearing bundles also prove the last-message
running hash.

All three built-in EVM bundle verifiers receive the local Channel record's
`channelContext = channelId32 || peerServiceAddress20`. The QBFT and Sei verifiers require
the service address to match the trusted anchor's service address. Ethereum uses the
service address stored in the channel context. The state proof authenticates that
service account or Sei store key. Queue slot keys must equal `keccak256(channelId32 || uint256(11))`
plus the exact field offsets `{1,2,4,5,15}`. A bundle that carries messages may also prove the
running-hash slot of its last message `L`, `_messageQueues[channelId][L].runningHashAfterProcessing`,
at `keccak256(uint256(L) || keccak256(channelId32 || uint256(1))) + 1`. The Sei system contract
requires that slot for such a bundle. Without it, the QBFT and Ethereum system contracts keep the
peer's queue metadata, so the CLPR service checks the messages against `sentRunningHash`, the
running hash of `nextMessageId - 1`. A hash cannot be inverted, so the key is bound to `L` by
trying message IDs.
The QBFT verifier proves a non-zero value there, and the system contract binds the key to `L` in
`[ackedMessageId + messageCount, nextMessageId - 1]`, trying at most 512 message IDs.
The Ethereum and Sei verifiers bind the key by trying `nextMessageId - 1` first, then at most
10,000 IDs from `ackedMessageId + 1`. Each try costs a keccak256 hash that the system contract
does not charge gas for: the search is an interim solution until a bundle names its last message.
The sender's ClprService queues a new message only while `nextMessageId - ackedMessageId - 1` is
below its `max_queue_depth`, but queues replies without that check, so up to about twice
`max_queue_depth` messages can be unacknowledged. The search therefore covers every sender whose
`max_queue_depth` is at most 5,000. The verifier returns the running hash of `L` as proven, even
when the slot is empty: the sender deletes acknowledged messages, so an empty slot means
`L ≤ ackedMessageId`. A bundle without messages may prove such a slot; a bundle with messages that
proves one is rejected by the acked check below. When a bundle stops before `nextMessageId - 1`,
their system contracts scope the queue metadata to it: `next_message_id = L + 1` and
`sent_running_hash` is the proven running hash of `L`.
They also reject a bundle whose first message, `L - messageCount + 1`, is at or before the proven
`ackedMessageId`, taking `L = nextMessageId - 1` when the Ethereum bundle proves no last-message slot.
Proof order is irrelevant; duplicate, missing, and unrelated keys are rejected. A valid
state proof for another channel cannot satisfy these checks, even if its counters and
running hashes have the same values.

### Compact Commit

The Sei payload intentionally carries a compact commit, not the raw CometBFT commit:

- `height` is reconstructed from `signed_header.header.height`.
- `BlockID.hash` is reconstructed by hashing the signed header.
- `round`, `part_set_total`, and `part_set_hash` remain in the payload because they are
  part of each validator's canonical precommit sign bytes and are not reconstructable
  from the block header.
- `validator_address` is not carried per signature. Instead, `signers_bits` maps each
  compact signature to the trusted validator-set index.

`signers_bits` is interpreted most-significant-bit first within each byte. Bit `0`
selects `validator_set.validators[0]`, bit `1` selects `validator_set.validators[1]`,
and so on. The `signatures` list is ordered by the selected validator indices. For
example, `0010_0011` means:

```text
signatures[0] -> validator[2]
signatures[1] -> validator[6]
signatures[2] -> validator[7]
```

The verifier rejects:

- a `signers_bits` length that does not match the trusted validator-set size,
- bits set beyond the end of the validator set,
- fewer or more signatures than selected bits,
- any invalid Ed25519 signature for the derived validator public key,
- signed voting power that does not exceed two thirds of total trusted power.

The quorum rule is voting-power based, not signature-count based:

```text
valid iff signed_power * 3 > total_trusted_power * 2
```

The relay may trim extra signatures, but the verifier is responsible for enforcing that
the included signatures are exactly the validators selected by `signers_bits` and that
their voting power crosses the threshold.

### Validator-Set Updates

Additional signed headers are only needed when the verifier's trust anchor must advance
across validator-set changes. The verifier processes a bundle in three stages:

1. Verify and apply every `prior_validator_set_updates` entry against the running trust
   anchor. Each entry must change the validator set and advances the anchor height to the
   signed-header height plus one.
2. If `state_proof` is present, verify its signed header and storage proofs against the
   validator set produced by stage 1.
3. If the state-proof header's `next_validators_hash` differs from its
   `validators_hash`, require and authenticate `next_validator_set`, then advance the
   anchor again to the state-proof header height plus one.

If the current trust anchor is old and the latest header is signed by a newer validator
set, the endpoint provides the transition evidence in `prior_validator_set_updates`, for
example:

```text
trusted set A
  -> header signed by A commits next set B
  -> header signed by B commits next set C
  -> latest state proof signed by C
```

So the rule is:

```text
one signed header is sufficient for state proof finality
iff header.validators_hash matches the current trust anchor.
extra headers are for validator-set trust-anchor updates, not for finality depth.
```

When bundle-size limits prevent the endpoint from including enough transitions to reach
the validator set that signs the latest state proof, it sends a trust-update-only bundle.
Such a bundle contains one or more `prior_validator_set_updates` entries and omits
`state_proof`, `bundle_content`, and `next_validator_set`. It succeeds only by returning
the final advanced trust anchor, so the next bundle can continue from that point.

Future Sei verifiers may implement CometBFT light-client skipping or bisection proofs
to reduce sequential trust-anchor updates when validator-set overlap is sufficient. Until
that is explicitly implemented and verified, a bundle must provide enough signed
transition evidence for the verifier to move from its current anchor to the validator set
that signs the state proof. See the
[CometBFT light-client specification](https://cosmos-docs.mintlify.app/cometbft/latest/spec/light-client/Light-Client-Specification)
for the general validator-set update model.

### Sei System-Contract Return Checks

For a normal bundle, `SeiCometBftProofVerifier.verifyBundle` returns the verified block
hash, the relayed `ClprBundleContent` bytes, Merkle-proven queue metadata, and optionally
the final verifier-computed successor trust anchor. Before the EVM system contract
returns success, it parses the relayed `ClprBundleContent` and enforces:

- `content.metadata.next_message_id` equals the proven queue metadata.
- `content.metadata.received_message_id` equals the proven queue metadata.
- `content.metadata.state` equals the proven channel status slot.
- `content.metadata.sent_running_hash` and `received_running_hash` equal the proven
  storage values.
- If no rotation was proven, `content.new_trust_anchor` must be empty.
- If rotation was proven, the returned `new_trust_anchor` is the verifier-computed
  successor. A relay may omit it or echo the same bytes, but it cannot substitute a
  different successor.

For a trust-update-only bundle, the system contract instead synthesizes a
`ClprBundleContent` containing only the final `new_trust_anchor` and
`new_trust_anchor_id`. This lets the CLPR service persist progress without messages or
queue metadata.

This keeps source-ledger proof verification and CLPR bundle-content validation together:
the relay provides the bundle content, but the native Sei verifier decides whether the
metadata and trust-anchor fields are consistent with the authenticated Sei state.

## Where verifier addresses come from

A verifier `ContractID` lives in two places:

1. **Per-channel** (spec §5.1.5 — verifier immutability): the channel record
   `ClprChannel.verifier_contract` is set at `createChannel` time and never
   changes for the life of the channel.
2. **Per-config**: the `ClprLedgerConfiguration` itself carries a config-verifier address
   that is used to authenticate `ClprConfigUpdate` control messages (lazy propagation).

`ClprSubmitBundleHandler` reads (1) when verifying inbound message bundles, and (2)
implicitly when applying any prepended `ConfigUpdate`.

## Verification flow inside `ClprSubmitBundleHandler` (spec §4.2)

1. Lookup channel.
2. Create the verifier via `ClprVerifiers.createVerifier(channel.verifier_contract)`.
3. Call `verifyBundle(payload, ctx)` — receives `ClprBundleContent`.
4. Hiero-side checks (these run *after* the verifier returns and are NOT delegated to the
   contract):
   - Monotonic + contiguous message IDs against `channel.last_received_message_id`.
   - Recompute received running hash with `ClprHashUtils` and compare.
   - Response ordering invariant (spec §4.5).
5. Apply control messages then dispatch data messages. Each app dispatch is a child
   contract call with `clpr.appDispatchGasLimit`.

A `verifyBundle` failure → `CLPR_BUNDLE_VERIFICATION_FAILED`. A running-hash or ordering
failure → channel moves to `PAUSED` (spec §4.5).

## Gotchas

- **Reentrancy:** the verifier contract and target application contracts can call back
  into Hiero. Handlers run inside the regular consensus call frame; the same reentrancy
  semantics as any other contract call apply (spec §8.5). No CLPR-specific reentrancy
  guard exists.
- **Reorg risk:** the verifier may need to require finality on the source side
  (spec §8.3); that policy is encoded in the verifier contract, not in Hiero.
- **Upgradeability:** spec §8.8 — proxy verifiers are dangerous; the channel
  immutability rule (§5.1.5) does not stop a verifier owner from rotating implementations
  underneath. There is no Hiero-side check for this.
- **No native bypass:** `ClprVerifiers` creates only `EvmClprVerifier`s, and
  `BuiltinVerifierIdentity` lists the built-in verifiers only to identify them, so there are
  no native verifiers. All verifications go through `EvmClprVerifier`, including the
  built-in system contracts, which thus pay an EVM round-trip. Canton was briefly a native
  `ClprVerifier` reached through a `VerifiersRegistry`; that path could not run local
  prevalidation, so every inbound Canton bundle was dropped before submission. It is now the
  `0x173` system contract.

## Verifier ABI returns

[`ClprVerifierAbi`](../../../../hedera-clpr-service-impl/src/main/java/com/hedera/node/app/service/clpr/impl/verifier/ClprVerifierAbi.java)
defines the return tuples shared by the node and the built-in verifier translators.

|           Verifier method           |      Output schema      |                                                     Returned fields                                                      |
|-------------------------------------|-------------------------|--------------------------------------------------------------------------------------------------------------------------|
| `verifyConfig(bytes,bytes32,bytes)` | `VERIFY_CONFIG_OUTPUTS` | Channel context, chain ID, service address, timestamp, throttles, initial trust anchor and its ID, and endpoint manifest |
| `verifyBundle(bytes,bytes,bytes)`   | `VERIFY_BUNDLE_OUTPUTS` | Queue metadata, `bytes[]` message payloads, successor trust anchor and its ID, and endpoint manifest                     |

Each entry in the bundle's message array contains a PBJ-encoded
`ClprMessagePayload`. `EvmClprVerifier` decodes the outer ABI tuple and uses those
entries to build a `ClprBundleContent` for the handler. A payload with an empty
one-of represents a redacted slot, for which the handler emits a `REDACTED`
reply. A manifest version of zero indicates that the verifier supplied no
bundle manifest update.

Verifier returns must use canonical ABI layout. Encode dynamic values in field or
array order with contiguous tails and no trailing bytes, and encode strings as
well-formed UTF-8. Invalid returns yield `CLPR_VERIFIER_CONFIG_FAILED` or
`CLPR_BUNDLE_VERIFICATION_FAILED`, respectively. The bundle check applies during
local prevalidation and consensus handling.

A return must match the declared tuple exactly. An extra trailing field fails like
any other trailing bytes, so a change to a verifier return ABI needs a new,
versioned interface rather than an appended field.

This requirement also applies to existing channels. A channel retains its bound
verifier, so custom verifier contracts that emit noncanonical returns must use
canonical encoding to continue verifying bundles.

## Adding a built-in verifier

Built-in verifiers are system contracts, reached through `EvmClprVerifier` like any
deployed verifier. Do not implement `ClprVerifier` for them: a native `ClprVerifier` has no
local-prevalidation path (`verifyBundleLocally` throws by default). Follow the Ethereum
(`0x171`) and Canton (`0x173`) system contracts in `hedera-smart-contract-service-impl`:

1. Put the proof logic in `hedera-clpr-service-impl` under `verifier/<ledger>/` as plain
   static or instance methods (not a `ClprVerifier`), and export the package to the
   smart-contract module.
2. Add `<Ledger>VerifierSystemContract`, its call factory, call attempt, and
   `verifyConfig(bytes,bytes32,bytes)` / `verifyBundle(bytes,bytes,bytes)` translators and
   calls with the return schemas in `ClprVerifierAbi`.
3. Add a `BuiltinVerifierIdentity` constant with its contract number, display name and a
   new permanent identity name. It has no account record, so this is how CLPR recognizes it,
   and the identity name fixes its fingerprint.
4. Register it: add the system contract to `ProcessorModule.provideHederaSystemContracts`'
   parameters and a `builtInVerifierEntry(<CONSTANT>, <system contract>)` to its map, and its
   `<Ledger>VerifierTranslatorsModule` to `ProcessorModule`'s module includes; and add
   `SystemContractMethod.SystemContract` and `Category` entries. Extend
   `AbstractClprSystemContract`, which gives the system contract the CLPR input limits and the
   `[CLPR-VERIFY-NATIVE]` debug logs. `ProcessorModuleTest` fails if a constant has no system
   contract at its address.
5. If the call reads state, use a typed `HederaNativeOperations` accessor (such as
   `readableMessageQueueStore()`), never `storeFactory()`, which throws in the query
   context that local prevalidation uses.
