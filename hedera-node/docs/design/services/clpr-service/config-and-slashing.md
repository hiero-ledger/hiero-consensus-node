# CLPR Configuration, Fees & Slashing (Hiero)

> Prereq: `clpr-service-spec.md` §4.6 (Slashing Decision), §7 (Configuration Parameters).
> This doc covers concrete Hiero values: `ClprConfig` keys (with defaults), the slashing
> math in `ClprSlashingUtils`, and the fee-calculator wiring.

## `ClprConfig` (`com.hedera.node.config.data.ClprConfig`)

`@ConfigData("clpr")` — every key below is `clpr.<name>`. Keys with `@NetworkProperty`
are network-wide (in genesis bootstrap) and need a `network update` to change at runtime;
others are node-local.

### Top-level

|        Key        | Default | Network? |                                                 Purpose                                                  |
|-------------------|---------|----------|----------------------------------------------------------------------------------------------------------|
| `enabled`         | `false` | yes      | Master flag. When `false`, CLPR APIs are inert and CLPR system contracts behave as nonexistent accounts. |
| `protocolVersion` | `1`     | yes      | CLPR protocol version seeded into `LEDGER_CONFIGURATION`.                                                |

There is no CLPR chain ID property. The CAIP-2 `chain_id` seeded into `LEDGER_CONFIGURATION` at genesis is
derived from the network's HIP-26 EVM chain ID, `contracts.chainId`, as `eip155:<contracts.chainId>`:

|   Network   | `contracts.chainId` | CLPR `chain_id` |
|-------------|---------------------|-----------------|
| mainnet     | `295`               | `eip155:295`    |
| testnet     | `296`               | `eip155:296`    |
| previewnet  | `297`               | `eip155:297`    |
| dev/preprod | `298`               | `eip155:298`    |

### Ledger configuration file (see [Throttles inside `ClprLedgerConfiguration`](#throttles-inside-clprledgerconfiguration))

|               Key                |                  Default                   | Network? |                                        Purpose                                         |
|----------------------------------|--------------------------------------------|----------|----------------------------------------------------------------------------------------|
| `ledgerConfigurationFile`        | `data/config/clprLedgerConfiguration.json` | no       | File whose throttles are seeded into `LEDGER_CONFIGURATION` at genesis.                |
| `upgradeLedgerConfigurationFile` | `clprLedgerConfiguration.json`             | no       | File in `networkAdmin.upgradeSysFilesLoc` whose throttles are applied at each upgrade. |

### Stake / slashing economics (consumed by `ClprSlashingUtils`)

|            Key            |            Default            | Network? |                                  Purpose                                   |
|---------------------------|-------------------------------|----------|----------------------------------------------------------------------------|
| `minLockedStake`          | `100 000 000` tinybars        | yes      | Required stake for `createConnector`; transferred to `stakingAccount`.     |
| `stakingAccount`          | `0.0.803` (account num `803`) | yes      | Holds locked connector stake; created at genesis/upgrade if CLPR enabled.  |
| `slashBasePenalty`        | `10 000 000` tinybars         | yes      | Base slash on first offence.                                               |
| `slashMultiplier`         | `2`                           | yes      | Geometric escalation factor per repeat offence.                            |
| `slashBanThreshold`       | `5`                           | yes      | Cumulative offences after which a connector is banned.                     |
| `endpointPenaltyTinybars` | `5 000 000`                   | yes      | Penalty paid by source connector to the submitting endpoint per spec §4.6. |
| `messageExecutionCost`    | `1 000 000`                   | yes      | Notional cost component used in fee/refund maths.                          |
| `endpointMarginPercent`   | `10`                          | yes      | Endpoint margin (% of recovered cost) per spec §3.3.3.                     |

### Sync orchestration (CLPR-4.3, used by `ClprChannelManager` / `ClprEndpointClient`)

|               Key                | Default  | Network? |                                       Purpose                                        |
|----------------------------------|----------|----------|--------------------------------------------------------------------------------------|
| `maxConcurrentSyncs`             | `4`      | no       | Semaphore cap on in-flight outbound syncs.                                           |
| `syncTimeoutSeconds`             | `30`     | no       | Deadline of outbound and inbound syncs.                                              |
| `reputationDecaySeconds`         | `300`    | no       | Half-life of peer reputation.                                                        |
| `retryInitialDelayMs`            | `1 000`  | no       | Backoff base.                                                                        |
| `retryMaxDelayMs`                | `30 000` | no       | Backoff cap.                                                                         |
| `retryMaxAttempts`               | `5`      | no       | Max retries before circuit-break.                                                    |
| `circuitBreakerCooldownSeconds`  | `120`    | no       | Cooldown after circuit opens.                                                        |
| `syncMaxDeferralsWithoutSuccess` | `5`      | no       | Peer close reasons allowed between successful syncs before each counts as a failure. |

### Inbound misbehaviour (CLPR-4.6, used by `InboundSyncThrottle`)

|           Key           | Default | Network? |                   Purpose                   |
|-------------------------|---------|----------|---------------------------------------------|
| `maxInboundSyncsPerSec` | `10`    | no       | Sliding-window rate limit per peer.         |
| `shunDurationSeconds`   | `60`    | no       | Temporary shun length on rate-limit breach. |

### Queue monopolisation (CLPR-3.5, used by `ClprServiceApiImpl`)

|           Key            | Default | Network? |                                         Purpose                                          |
|--------------------------|---------|----------|------------------------------------------------------------------------------------------|
| `connectorQueueQuotaPct` | `50`    | yes      | Max % of total queue depth a single connector may occupy.                                |
| `maxQueueDepthCeiling`   | `10000` | yes      | Positive ceiling on newly configured local queue depth; does not revoke existing credit. |

### Dispatch gas budgets (CLPR-4.4 / 5.3)

|        Key         |   Default   | Network? |                                  Purpose                                  |
|--------------------|-------------|----------|---------------------------------------------------------------------------|
| `verifierGasLimit` | `8 000 000` | yes      | Gas for `ClprVerifier.verifyBundle` / `verifyConfig` (`EvmClprVerifier`). |

> `ClprCreateChannel` and `ClprSubmitBundle` each reserve `verifierGasLimit` from the network gas throttle
> (`contracts.maxGasPerSec` / `maxGasPerSecBackend`), the same way a contract call reserves its gas limit, so verifier
> execution can't run unthrottled.
>
> The dispatched verifier call must carry at least the EIP-7623 calldata floor for its input, about 40 gas per byte
> of (mostly non-zero) proof data. A Hiero state proof carries a ~13.7 KB TSS signature, so a `verifyConfig` call
> needs ~0.6M gas, a `verifyConfig` with an endpoint manifest proof ~1.2M, and a `verifyBundle` ~0.6M plus ~60K per
> message. An Ethereum mainnet-preset `verifyConfig` carries both sync committees' full key sets (2 × 512 keys,
> ~50 KB), so it needs ~2.1M, and ~2.2M with an endpoint manifest proof. The 8M default also covers a 126 KiB Hiero
> proof plus ABI arguments and verifier execution. Verifier dispatch rejects a configured limit above the effective
> gas limit per transaction (see below).
>
> At mainnet sizes, the Ethereum endpoint manifest proof also carries one non-signer proof (~419 bytes, ~16K gas) per
> sync committee member that did not sign its header, so `verifyConfig` grows as participation drops: ~2.4M gas at
> 512/512, and the default `verifierGasLimit` supports participation down to 480/512 (~2.91M). Raising
> `verifierGasLimit` lowers that floor until two size limits on the createChannel bind:
>
> |             Limit              |   Value   |    Configurable     |       Lowest participation that fits       |
> |--------------------------------|-----------|---------------------|--------------------------------------------|
> | gRPC transaction size          | 133,120 B | no (hard-coded)     | 342/512, the 2/3 supermajority (132,316 B) |
> | EVM calldata of `verifyConfig` | 131,072 B | yes (network prop.) | 345/512 (130,980 B, ~5.04M gas)            |
>
> The gRPC limit is `NettyGrpcServerManager.MAX_TRANSACTION_SIZE`; the calldata limit is
> `jumboTransactions.ethereumMaxCallDataSize`, which applies to every EVM call. The calldata limit binds first, so a
> mainnet channel can't be opened at 342–344/512 even though the verifier accepts that participation.
>
> Application-message dispatch gas is **not** a node-config value. `ClprSubmitBundleHandler`
> caps each application callback (`onClprMessage` / `onClprResponse`) at the per-Channel
> `ClprThrottles.maxGasPerMessage` throttle read from `LEDGER_CONFIGURATION` (spec §1.1, §6.0).
> The old `appDispatchGasLimit` config field was removed (#129).
>
> `clpr.enabled` defaults to `false`, so a fresh node keeps CLPR dormant. Set
> `clpr.enabled=true` explicitly to activate it after the `LEDGER_CONFIGURATION`
> singleton exists.

### Peer verification (used by `ClprCreateChannelHandler` and the Ethereum verifier)

|             Key             | Default | Network? |                                            Purpose                                            |
|-----------------------------|---------|----------|-----------------------------------------------------------------------------------------------|
| `maxPeerConfigFutureSkew`   | `300s`  | yes      | Furthest a peer configuration's timestamp may be ahead of consensus time at channel creation. |
| `ethereumTrustAnchorMaxAge` | `14d`   | yes      | Longest an Ethereum trust anchor may go unmoved; older anchors refuse every bundle.           |

A channel whose Ethereum anchor is older than `ethereumTrustAnchorMaxAge` cannot be re-anchored in place; it has to
be closed, and a new channel created from a recent light-client bootstrap.

## Throttles inside `ClprLedgerConfiguration`

Distinct from `ClprConfig` — these are *protocol-level* limits stored in state, changed
only by `CLPR_UPDATE_LEDGER_CONFIGURATION`. They are spec §7 fields
(`max_messages_per_bundle`, `max_message_payload_bytes`, etc.) and are enforced in
`ClprServiceApiImpl.sendMessage` and `ClprSubmitBundleHandler`.

Like `throttles.json` and the fee schedules, they are loaded from a file on disk
(`ClprLedgerConfigurationFile`). The file is a `ClprLedgerConfiguration` in protobuf JSON
that sets **only** `throttles`; the node fixes every other field (`chain_id`,
`protocol_version`, `service_address`, `timestamp`, trust anchors), and a file that sets any
of them is rejected:

```json
{
  "throttles": {
    "maxMessagesPerBundle": 17,
    "maxMessagePayloadBytes": 65536,
    "maxGasPerMessage": 15000000,
    "maxQueueDepth": 10000,
    "maxSyncBytes": 4194304,
    "maxPeerEndpoints": 100
  }
}
```

|              |              Throttles              |                    CLPR ledger configuration                     |
|--------------|-------------------------------------|------------------------------------------------------------------|
| Genesis file | `bootstrap.throttleDefsJson.file`   | `clpr.ledgerConfigurationFile`                                   |
| Fallback     | classpath `genesis/throttles.json`  | classpath `clpr/clprLedgerConfiguration.json` (the values above) |
| Upgrade file | `networkAdmin.upgradeThrottlesFile` | `clpr.upgradeLedgerConfigurationFile`                            |
| Applied by   | synthetic `FileUpdate`              | synthetic `ClprUpdateLedgerConfiguration` (payer `0.0.50`)       |

- **Genesis.** The throttles come from `clpr.ledgerConfigurationFile` if it exists and is valid,
  otherwise from the bundled resource. An invalid file (malformed JSON, unknown fields,
  non-throttle fields, or throttles that fail validation) is logged as an error and ignored.
- **Upgrade.** A file in `networkAdmin.upgradeSysFilesLoc` is applied by
  `SystemTransactions.doPostUpgradeSetup`, but only if its throttles differ from the current
  ones: every update sets a new `timestamp`, which queues a `ConfigUpdate` on every Channel.
  It is skipped while CLPR is disabled (and applied at the next upgrade with CLPR enabled),
  and when `LEDGER_CONFIGURATION` does not exist yet (it is then seeded from the same file).
  Without a valid file, the stored throttles are re-applied the same way, so an upgrade that
  lowers the effective gas limit also lowers the advertised `max_gas_per_message`. Raising the
  limit again does not raise it back: that needs an upgrade file or `CLPR_UPDATE_LEDGER_CONFIGURATION`.
- `max_gas_per_message` is capped at the effective gas limit per transaction in both cases, and the
  throttles are validated like `CLPR_UPDATE_LEDGER_CONFIGURATION` validates them. The effective
  limit is the most gas the EVM lets one contract call request: `contracts.maxGasPerTransaction`,
  lowered to `contracts.maxGasPerSec` while `contracts.throttle.throttleByGas` is on. If that limit
  is zero (the gas throttle admits no contract call), seeding the ledger configuration (at genesis,
  or at an upgrade that finds none) caps `max_gas_per_message` at
  `contracts.maxGasPerTransaction` instead (and leaves it uncapped if that is zero too), since a
  zero would fail validation and outlive the corrected gas limit. Until the limit is positive
  again, an upgrade does not update an existing ledger configuration (neither from a file nor by
  re-capping), and `CLPR_UPDATE_LEDGER_CONFIGURATION` is rejected, since any
  `max_gas_per_message` would exceed the limit.
- A `0.0.121` update to these gas properties between upgrades takes effect immediately, but the
  advertised `max_gas_per_message` is only re-capped at the next upgrade. Until then it may exceed
  the effective limit; callbacks still receive at most the effective limit.
- Local `max_queue_depth`, `max_message_payload_bytes`, `max_sync_bytes` and `max_messages_per_bundle`
  are expand-only. Lowering any one rejects the entire admin transaction with
  `INVALID_CLPR_CONFIGURATION`. Queue depth increases must also fit the positive
  `clpr.maxQueueDepthCeiling` (default 10,000). Lowering this ceiling does not shrink an existing
  larger limit, but prevents further increases. Gas and endpoint limits remain adjustable.
- Growth ceilings are 64 KiB per DATA payload, 4 MiB per sync frame, 1,000 messages per bundle
  and `clpr.maxQueueDepthCeiling` for queue depth. Genesis caps each field before advertising it.
  Upgrades use `max(existing, min(requested, ceiling))` for each field, preserving legacy
  advertisements. If the resulting throttles match the stored configuration, the timestamp stays unchanged.
- The file is node-local. As with `throttles.json`, every node must have an identical file, or
  nodes seed different state and ISS.

> Two throttle layers: `ClprConfig` for node behaviour (sync rate, retries),
> `ClprLedgerConfiguration.throttles` for protocol-observable bundle/queue/payload
> limits. Don't conflate.

## Fees: `ClprFeeCalculator`

(`hedera-clpr-service-impl/.../impl/calculator/ClprFeeCalculator.java`)

A single record parameterised by `HederaFunctionality` + `TransactionBody.DataOneOfType`.
For each CLPR functionality, `ClprServiceImpl.serviceFeeCalculators()` produces one
calculator instance. Each looks up its base fee from the platform `FeeSchedule` via
`lookupServiceFee` — no CLPR-specific fee maths beyond reading the schedule.

`FacilityInitModule.provideClprServiceFeeCalculators` exposes the set into the standard
fee plumbing, so CLPR fees ride the normal fee-schedule path and are tunable through the
fee schedule update mechanism, not config.

## Slashing: `ClprSlashingUtils`

Pure function `slashConnector(connector, offences, config) → SlashResult`.

Inputs from `ClprConfig`: `slashBasePenalty`, `slashMultiplier`, `slashBanThreshold`,
`endpointPenaltyTinybars`, `endpointMarginPercent`.

Algorithm (matches spec §4.6):

```
penalty = slashBasePenalty × (slashMultiplier ^ offences)
banned  = (offences + 1) ≥ slashBanThreshold
endpoint_payout = min(endpointPenaltyTinybars,
                       penalty × endpointMarginPercent / 100)
new_locked_stake = max(0, connector.locked_stake − penalty)
```

Returned `SlashResult(updatedConnector, penaltyAmount, banned)` is consumed by
`ClprSubmitBundleHandler`, which also credits the submitting endpoint with
`endpoint_payout`. If `banned`, the connector record stays in state but
`deleteConnector` is blocked while banned (per `ClprDeleteConnectorHandler`).

### Which `ClprMessageReplyStatus` triggers a slash?

(Spec §4.6, Hiero implementation):
- `APPLICATION_ERROR` — no slash (the destination application call failed or could not run).
- `CONNECTOR_NOT_FOUND` — slashes source connector when the reply arrives (lied about their own ID).
- `CONNECTOR_UNDERFUNDED` — slashes the destination connector when the Data Message is processed,
and the source connector when the reply arrives.
- `SUCCESS` — no slash. `CLOSING` and `DRAINED` channels still dispatch inbound Data Messages
and use the normal charging and reply-status rules; there is no separate channel-closed reply status.
See canonical [§2.1.1](https://github.com/LFDT-CLPR/clpr-spec/blob/945082d69e65dd0fd9e9bdf8d59cb8121579f6fd/clpr-service-spec.md#211-channel-status-transitions).

The endpoint payout always goes to the *submitting* endpoint, regardless of which side
is at fault. See `ClprSubmitBundleHandler` for the exact branches.

## Success-path economics

This subsection describes the normal (non-slash) revenue flow for a successful inbound
bundle dispatch. Readers often focus on slashing because the doc is titled
"config and slashing," but steady-state revenue matters more for understanding connector
and endpoint incentives.

### Per-message charge on successful dispatch

Application execution gas is paid to the network by the original bundle payer through
one escrow created immediately before the first EVM dispatch. Early validation failures
create no escrow. Bundles reserve before processing DATA or response payloads,
including before reversible connector compensation or slashing payouts. This prevents
those transfers from backing the parent's gas payment, even when a callback is later
skipped. The parent holds the full transaction gas allowance until completion,
then refunds unused fees. A later parent rollback retains payment for executed gas.
Verifier billing is capped at 300,000 units and collected only once, even when the native
fee calculator also settles byte charges. Already charged base/byte fees count against
the payer's signed maximum together with the escrow and the full possible endpoint
misbehavior penalty. Penalty headroom is reserved before bundle validation without
collecting the penalty; collection occurs only when the penalty applies.

A receiving DATA connector reimburses actual gas plus the existing flat endpoint
compensation (`messageExecutionCost + messageExecutionCost * endpointMarginPercent / 100`).
The worst-case reimbursement is debited before the callback and unused reimbursement
is returned afterward. Response callbacks reimburse actual gas without the DATA flat
compensation; absent or underfunded source connectors skip best-effort delivery.
Callbacks rejected by consensus throttling before execution incur no gas charge,
so their entire gas reimbursement is returned to the connector.

Verification and callback execution share the effective gas limit per transaction
(`contracts.maxGasPerTransaction`, lowered to `contracts.maxGasPerSec` while the gas throttle is on). A successful
verifier releases unused root-frame gas after accounting for intrinsic gas, the calldata floor
and the fee owed. EVM billing refunds leave execution capacity unchanged. Remaining callbacks share the
available gas, with each grant capped by `maxGasPerMessage`. See [E-10](clpr-hiero-spec.md#e-10-application-execution-gas-and-endpoint-compensation)
for pricing, rollback, and grant-allocation details.

### Slashing payouts (non-success path)

On a slash event, the endpoint payout comes from the slashed stake (not from a
separate charge). See the "Slashing" section below for the formula. The submitting
endpoint receives the payout regardless of which side was at fault.

## Tuning checklist

When you change CLPR economics:

1. Decide whether the lever is per-node (`ClprConfig` non-network) or
   network-consensus (`@NetworkProperty` or `ClprThrottles` in
   `LEDGER_CONFIGURATION`).
2. For network-consensus levers, change requires either an upgrade with a revised
   `clprLedgerConfiguration.json` *or* a `CLPR_UPDATE_LEDGER_CONFIGURATION` admin tx (for
   throttles only — stake/slashing live in `ClprConfig`).
3. Update unit tests in `ClprSlashingUtils` test class and any handler tests that pin
   default values.
