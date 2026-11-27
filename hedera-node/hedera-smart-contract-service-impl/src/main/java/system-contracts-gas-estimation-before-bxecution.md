# System Contracts Gas Estimation Before Execution

## TL;DR

- **Problem:** system contracts do their real work in `execute()` and compare gas only afterwards, so a call with
  almost no gas still costs every node full CPU (a cheap, repeatable DoS).
- **Decision:** add a side-effect-free gas-estimation step to `Call`, and let the framework check it before
  `execute()`; on insufficient gas it externalizes the same `INSUFFICIENT_GAS` outcome as today, without executing.
- **Affected:** Mirror Node (`eth_estimateGas` relies on the `INSUFFICIENT_GAS` shape; must be validated). Execution
  team (approves the ADR, owns the gas-calculation moves). Relay/SDK: no change expected, since happy-path gas and the
  insufficient-gas result are preserved.
- **Timeline:** SC team work is 39d in total, Execution team items are not estimated yet; see
  [Feature Slicing](#feature-slicing). The Execution items do not block the security fix.

## Context and Problem Statement

A Hedera "system contract" call (HAS/HSS/HTS/Exchange Rate/PRNG) runs its real logic (cryptographic signature verification, dispatch of a synthetic HAPI transaction, state mutation) inside `Call.execute(MessageFrame)`.

The framework only compares the call's reported `gasRequirement` against `frame.getRemainingGas()` after `execute()` has already returned:

- `insufficientGas` is computed after `AbstractNativeSystemContract.resultOfExecuting` -> `call.execute(frame)`, purely for record/receipt-status bookkeeping. It has no effect on whether the work already happened.
- `CustomMessageCallProcessor.doExecuteSystemContract` -> `systemContract.computeFully(...)` (which transitively calls the above) runs at `processors/CustomMessageCallProcessor`, before the actual EVM gas guard (`frame.getRemainingGas() < gasRequirement` → `INSUFFICIENT_GAS` halt). This ordering is deliberate per the method's own doc comment: "the system contracts do not calculate their gas requirements until after the call to computePrecompile."

Concretely, this class of defect lets an attacker invoke a system contract call while supplying far less gas than the call will actually need, and the node performs the call's real, expensive work anyway, before ever comparing the reported cost against the gas the caller paid for. The caller's outer `gasUsed`/fee is unaffected by whether that inner work actually ran, so the work is effectively free.

For example, a call whose real cost scales with the size or complexity of some on-chain input (such as the number of keys on an account it must cryptographically check against) can be pointed at an input crafted to maximize that cost, while the call itself is issued with a minimal gas stipend (e.g. `gasLimit: 1`), the node still performs the full, unpaid work, because the check happens only after the work completes.

Repeated as low-gas child calls, up to `handle.maxFollowingRecords` (50) per parent transaction, this turns one cheap transaction into a network-wide CPU-exhaustion / `CONSENSUS_GAS_EXHAUSTED` (Ops Duration) denial-of-service, since every consensus node deterministically repeats the same unpaid work during the handle phase, for roughly $0.01/second of sustained attacker cost (2 parallel transactions/second).

How do we structurally close this class of bug across all system contracts, without requiring every call to re-derive its cost from a dispatch result it hasn't produced yet?

## Decision Drivers (Implementation Pillars)

- Must eliminate "expensive work happens even though gas was always insufficient" for every system contract call, since the same framework ordering applies everywhere.
- Must not require dispatching (or otherwise fully executing) a call to learn its gas cost. Dispatch itself is part of the "expensive work" being gated.
- Minimize behavior change for calls that already have sufficient gas: no change to externally
  observable success semantics, gas charged, or record content on the happy path.
- Should close any translation-time instance of this bug, where expensive work runs during call
  construction rather than inside `execute()`, which a per-`execute()` guard alone would miss.
- Should not silently regress if a future call is added without the guard: the previous incident
  (`isAuthorized`) happened precisely because nothing forced the check to exist.
- Must stay fully EVM compatible: the fix must not change standard EVM gas-accounting semantics, so existing tooling, gas estimators, and audited contracts keep behaving the same way they do on any other EVM chain.

## Considered Options

- ❌ **Option 1: Per-call self-guard.** Each `Call.execute()` computes `gasRequirement` first (reordering where the calculation currently follows a dispatch) and returns immediately, without doing the expensive part, when `frame.getRemainingGas() < gasRequirement`. This is the pattern `IsAuthorizedRawCall` already uses (`has/isauthorizedraw/IsAuthorizedRawCall.java:96-98`).
  - Pros:
    - Requires no interface change: purely additive per call.
    - It is exactly the pattern already proven correct in `IsAuthorizedRawCall`.
  - Cons:
    - Nothing stops a future call from being added without the guard. This is exactly how `isAuthorized` diverged from `isAuthorizedRaw` in the first place.
  - Discarded because: nothing stops a future call from being added without the guard
- ✅ **Option 2: Structural two-phase `Call` contract.** Add a gas-estimation method to the `Call` interface, separate from `execute()`. Isolate each call's gas-estimation logic out of `execute()` and move its implementation into that new method. The framework (`AbstractNativeSystemContract`, `CustomMessageCallProcessor`) then calls this method first and refuses to call `execute()` at all when gas is insufficient. The guard becomes structural: a new `Call` implementation cannot forget it.
  - Pros:
    - The guard cannot be forgotten by a future author. It is enforced by the framework, not by convention.
    - It gives a single place (`AbstractNativeSystemContract`/`CustomMessageCallProcessor`) to reason about and test the guard itself, in addition to per-call tests.
  - Cons:
    - It still requires the same per-call reordering work as Option 1 underneath.
    - It requires an interface change, which ripples into every existing `Call` implementation and test fixture, even ones with no bug today.
- ❌ **Option 3: Parent-frame charge-through on `INSUFFICIENT_GAS`.** Leave execution ordering as-is, but when a child frame reports `INSUFFICIENT_GAS`, charge the parent frame
  `min(parent.remainingGas, child.requiredGas - child.remainingGas)` to make cheap repeated attempts non-viable within one transaction.
  - Pros:
    - It is a smaller, more contained change (localized to `CustomMessageCallProcessor`/the call-opcode handling) than touching every `Call` implementation.
  - Cons:
    - It addresses the amplification (looping cheap child calls) but not the base case (a single call still performs unpaid work once).
    - It does not stop the exact harm described in the report. One ~$0.06 transaction still forces the uncharged cryptographic work. It only prevents that from being repeated cheaply many times within a single transaction.
    - It breaks EVM compatibility: standard EVM CALL semantics (EIP-150) never charge a parent more than the stipend it forwarded, but this charges extra based on the callee's real cost.
    - It changes the behavior of existing, non-malicious calls that already rely on today's gas accounting, not just the exploited ones.
  - Discarded because: it breaks EVM compatibility
- ❌ **Option 4: Patch `IsAuthorizedCall` only.** Fix the one reported call site and stop there.
  - Pros:
    - It is the smallest possible change and ships fastest.
  - Cons:
    - The survey found the identical "compute cost after doing the work" ordering in essentially every mutating HTS/HSS/HAS call and a second, distinct instance in `SignScheduleTranslator`, so a scoped fix leaves the framework defect in place everywhere else.
  - Discarded because: identical problem is present in every HTS/HSS/HAS call, so a scoped fix leaves the framework defect in place everywhere else.

## Proposed Decision Outcome

Chosen option: **Option 2 (structural two-phase `Call` contract)**. Add a gas-estimation method to the `Call` interface, distinct from `execute()`, so gas estimation becomes a first-class step of the contract instead of logic buried inside `execute()`. Isolate each call's existing gas-estimation logic out of `execute()` and move it into this new method, then have the framework (`AbstractNativeSystemContract`, `CustomMessageCallProcessor`) call it before `execute()`, refusing to run `execute()` at all when `frame.getRemainingGas()` is insufficient.

### `Call` changes

**1. New method `gasRequirement`:**

```java
/**
 * Computes the gas this call requires, without executing it. Must be side-effect free (no dispatch, no state
 * mutation, no record creation) and must return the same value that `execute(frame)` reports as its gas requirement.
 */
default long gasRequirement(@NonNull MessageFrame frame) {
    return 0L; // migration default: no early check, the existing post-execute check still applies
}
```

- The name matches the `gasRequirement` already used by `SystemContractGasCalculator` and `FullResult`, and the "After"
  diagram below.
- It takes the `MessageFrame` like `execute(frame)`, for config and state access.
- The default of `0` is temporary and only exists so calls can be migrated one by one (Feature Slicing, issues 3-6).
  Once all calls are migrated, the default is removed and the method becomes abstract, with no default, so every `Call`
  must implement it and a new `Call` cannot forget it.

**2. `execute` signature change:** `execute` receives the estimated value, so it reuses it instead of recomputing it (see
Consequences).

```java
/** Existing, kept during migration so unmigrated calls compile and behave as today. */
default PricedResult execute(@NonNull MessageFrame frame) {
    return execute();
}

/**
 * Executes the call after the framework has checked gas. {@code gasRequirement} is the value returned by
 * {@link #gasRequirement(MessageFrame)} for this same call and frame; use it instead of recomputing.
 */
default PricedResult execute(@NonNull MessageFrame frame, long gasRequirement) {
    return execute(frame);
}
```

Practically, this means:

1. Add the new gas-estimation method to the `Call` contract, and change the framework so gas sufficiency is checked against it before `execute()` runs, closing the "next call forgets the guard" risk.
2. For each existing call, extract its gas-estimation logic out of `execute()` and move it into the new method, so the framework's check runs before any dispatch/crypto/mutation.
3. When the check fails, the framework must externalize the same outcome that `resultOfExecuting` produces today for insufficient gas, without calling `execute()`:
   - For calls that dispatch: a record for the call with status `INSUFFICIENT_GAS`, and a contract call result with `errorMessage` = `INSUFFICIENT_GAS`, `gasUsed` = the call's `gasRequirement`, `gas` = remaining gas, and the original sender, contract and function parameters (the `asResultOfInsufficientGasRemaining` / `txAsResultOfInsufficientGasRemaining` shape, including the `BLOCKS` stream mode handling).
   - For view calls: failure externalized with status `INSUFFICIENT_GAS` and an empty output.
   - The frame still halts with `INSUFFICIENT_GAS` in `CustomMessageCallProcessor`.
4. Some functions currently do expensive work (e.g. cryptographic verification) at call-construction time, before a `Call` / gas figure exists, rather than inside `execute()`. These need refactoring as a separate sub-task: move that logic out of construction and into `execute()`, so it runs after the gas-estimation check instead of before it.
   - See `Feature Slicing`
   - See the `Classification` and `Possibly move gas calculation to services` columns in the tables below.

### Before / After Diagram

**Before** (gas is only checked after `execute()` already did the expensive work):

```mermaid
sequenceDiagram
    participant F as Framework
    participant C as Call
    F->>C: execute(frame)
    C->>C: do expensive work (crypto / dispatch / mutation)
    C-->>F: PricedResult(gasRequirement)
    F->>F: frame.getRemainingGas() < gasRequirement ?
    Note over F: too late — expensive work already ran,<br/>this only affects record/receipt status
```

**After** (Option 2: gas is estimated and checked before `execute()` runs):

```mermaid
sequenceDiagram
    participant F as Framework
    participant C as Call
    F->>C: gasRequirement(frame)
    C-->>F: gasRequirement
    F->>F: frame.getRemainingGas() < gasRequirement ?
    alt insufficient gas
        Note over F,C: execute() is never called — no expensive work runs
        F-->>F: INSUFFICIENT_GAS halt
    else sufficient gas
        F->>C: execute(frame)
        C->>C: do expensive work (crypto / dispatch / mutation)
        C-->>F: PricedResult
    end
```

### Consequences

**Pros:**

- It eliminates the entire bug class, not just the reported instance.
- New `Call` implementations are safe by construction. The framework enforces the check rather than relying on each author remembering the `IsAuthorizedRawCall` pattern.
- No user-visible behavior changes on the happy path (sufficient gas): the same `gasRequirement` value is reported, just computed earlier.
- For most calls the fix is a reorder, not a new estimation mechanism. The pricing primitive
  (`SystemContractGasCalculator.gasRequirement`) already works from the decoded `TransactionBody` alone.

**Cons:**

- It touches on the order of 60 call classes across HAS/HSS/HTS, which is a large review surface even if each individual change is small and mechanical.
- Changing the `Call` interface is a breaking change for any test fixture or fake that implements `Call` directly; these need to be inventoried and updated alongside production code.
- `SignScheduleTranslator`'s translation-time verification needs a different fix shape than the rest of the calls.
- A small number of calls (e.g. `ClassicCreatesCall`, which also prices a tinybar-value surcharge via `feeCalculatorPriceInTinyBars` alongside its fixed gas cost) mix gas pricing with other cost computations that must be reviewed individually to confirm the reorder is safe.
- Gas may be estimated twice: once by the new gas-estimation method before `execute()`, and again inside `execute()`
  where it still reads the same state (e.g. `checkForCustomFees` and lazy-creation account lookups for transfers). This
  adds cost, and the two reads could disagree if state changes between them. The gas-estimation method must be
  side-effect free, and `execute()` should reuse its result rather than recompute it.
- The insufficient-gas outcome is today produced from the result of `execute()` (for dispatching calls it reuses the
  record builder that the dispatch created). Without dispatching, the framework must create and populate that record
  itself so the externalized result stays identical. This needs a way to build the record without running the dispatch,
  and every call kind (dispatching, view, `ScheduleNativeCall`, calls with `nonGasCost`) must be covered, otherwise the
  records of insufficient-gas transactions would differ from today.
- Some records may still differ from today in rare situations after this feature, because a record built by the
  framework (without the dispatch) is not guaranteed to be field-for-field identical to the one a real dispatch
  produced. Cases like next one are expected, so they are searched for in a separate investigation
  (Feature Slicing, SC team, issue 10). Known example:
  - `ClassicCreatesCall`: its result carries a non-zero `nonGasCost`
    (`gasPlus(...)`), which the insufficient-gas result
    writes into the contract call result `amount`
    (`asResultOfInsufficientGasRemaining`). All other calls use `gasOnly`,
    so their `amount` is 0.

### Per Function Details

Classification:

- `Computable before execution` means the gas requirement is already knowable from decoded call parameters or static config alone, no dispatch needed.
- `Requires reordering` means gas is currently computed from or after a dispatch, but `SystemContractGasCalculator.gasRequirement` only needs the decoded `TransactionBody`, not the dispatch's result, so moving the gas calculation earlier is sufficient.
- `Requires changes` means a simple reorder is not enough, e.g. the expensive work happens before any `Call`/gas figure even exists

#### **Exchange Rate**

|                **Function**                 |              **Call class**               |     **Classification**      |            **Possibly move gas calculation to services**             |                                                                                                                                        **Reason**                                                                                                                                        |
|---------------------------------------------|-------------------------------------------|-----------------------------|----------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `tinycentsToTinybars / tinybarsToTinycents` | `ExchangeRateSystemContract.computeFully` | Computable before execution | Yes, currently via `ContractsConfig.precompileExchangeRateGasCost()` | `gasRequirement = contractsConfigOf(frame).precompileExchangeRateGasCost()`: fixed config value (ExchangeRateSystemContract.java:55) set before the simple conversion arithmetic (ExchangeRateSystemContract.java:60-66); only a cheap cached `currentExchangeRate()` read, no dispatch. |

#### **PRNG**

|      **Function**       |          **Call class**           |     **Classification**      |                  **Possibly move gas calculation to services**                   |                                                                                                                                                  **Reason**                                                                                                                                                  |
|-------------------------|-----------------------------------|-----------------------------|----------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `random256BitGenerator` | `PrngSystemContract.computeFully` | Computable before execution | No, already via `gasCalculator.viewGasRequirement()`/`canonicalGasRequirement()` | `gasRequirement = calculateGas(frame)` (PrngSystemContract.java:75) via static canonical-price lookup (PrngSystemContract.java:197-205): computed before the entropy read (PrngSystemContract.java:80) or the record-only `dispatch(...)` (PrngSystemContract.java:126); no crypto, no fee-schedule pricing. |

#### **HAS**

|      **Function/Package**      |           **Call class**           |     **Classification**      |             **Possibly move gas calculation to services**             |                                                                                                           **Reason**                                                                                                           |
|--------------------------------|------------------------------------|-----------------------------|-----------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `isauthorized`                 | `IsAuthorizedCall`                 | Computable before execution | Yes, currently per-key cost via `HederaGasCalculatorImpl` unit prices | Gas computed cheaply from key count (IsAuthorizedCall.java:79-81); expensive `verifyMessage()` runs unguarded right after (IsAuthorizedCall.java:83-84): **the reported bug**.                                                 |
| `isauthorizedraw`              | `IsAuthorizedRawCall`              | Computable before execution | Yes, currently via `HederaGasCalculatorImpl` unit prices              | Gas from sig length/type constants (IsAuthorizedRawCall.java:79-87); explicit `frame.getRemainingGas() < gasRequirement` bail-out (IsAuthorizedRawCall.java:97-98) before crypto verification (IsAuthorizedRawCall.java:136+). |
| `hbarapprove`                  | `HbarApproveCall`                  | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                      | `dispatch(...)` (HbarApproveCall.java:36-37) runs before `gasCalculator.gasRequirement(body, DispatchType.APPROVE, sender)` (HbarApproveCall.java:39).                                                                         |
| `setunlimitedautoassociations` | `SetUnlimitedAutoAssociationsCall` | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                      | `dispatch(...)` (SetUnlimitedAutoAssociationsCall.java:36-37) precedes `gasRequirement` (`DispatchType.CRYPTO_UPDATE`, SetUnlimitedAutoAssociationsCall.java:39).                                                              |
| `getevmaddressalias`           | `EvmAddressAliasCall`              | Computable before execution | No, already via `gasCalculator.viewGasRequirement()`                  | Fixed `gasCalculator.viewGasRequirement()` (EvmAddressAliasCall.java:71); pure alias lookup, no dispatch.                                                                                                                      |
| `isvalidalias`                 | `IsValidAliasCall`                 | Computable before execution | No, already via `gasCalculator.viewGasRequirement()`                  | Fixed `viewGasRequirement()` (IsValidAliasCall.java:87).                                                                                                                                                                       |
| `hederaaccountnumalias`        | `HederaAccountNumAliasCall`        | Computable before execution | No, already via `gasCalculator.viewGasRequirement()`                  | Fixed `viewGasRequirement()` (HederaAccountNumAliasCall.java:65).                                                                                                                                                              |
| `hbarallowance`                | `HbarAllowanceCall`                | Computable before execution | No, already via `gasCalculator.viewGasRequirement()`                  | Fixed `viewGasRequirement()` (HbarAllowanceCall.java:43), no dispatch.                                                                                                                                                         |

#### **HSS**

|               **Function/Package**                |                                  **Call class**                                  |     **Classification**      |    **Possibly move gas calculation to services**     |                                                                                                                                                    **Reason**                                                                                                                                                    |
|---------------------------------------------------|----------------------------------------------------------------------------------|-----------------------------|------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `schedulecall (all variants)`                     | `DispatchForResponseCodeHssCall` (via `ScheduleCallTranslator`)                  | Requires reordering         | No, already via `gasCalculator.gasRequirement()`     | `dispatch(...)` (DispatchForResponseCodeHssCall.java:143-150) runs before `gasRequirement` (DispatchForResponseCodeHssCall.java:151-152, `DispatchType.SCHEDULE_CREATE_CONTRACT_CALL`).                                                                                                                          |
| `deleteschedule`                                  | `DispatchForResponseCodeHssCall` (via `DeleteScheduleTranslator`)                | Requires reordering         | No, already via `gasCalculator.gasRequirement()`     | Same shared class; `DispatchType.SCHEDULE_DELETE` (DeleteScheduleTranslator.java:139-145).                                                                                                                                                                                                                       |
| `signschedule (incl. authorizeSchedule)`          | `DispatchForResponseCodeHssCall` (via `SignScheduleTranslator`)                  | Requires changes            | No, already via `gasCalculator.gasRequirement()`     | Same shared pattern (`DispatchType.SCHEDULE_SIGN`). **Also:** `SignScheduleTranslator.getKeyForSignSchedule` (SignScheduleTranslator.java:220-256) runs real signature verification during call *construction*, before a `Call`/gas figure exists, needs its own fix, not covered by an `execute()`-level guard. |
| `hasschedulecapacity`                             | `HasScheduleCapacityCall`                                                        | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` | Fixed `viewGasRequirement()` (HasScheduleCapacityCall.java:65); only work is a cheap capacity check, no dispatch.                                                                                                                                                                                                |
| `getscheduledinfo (fungible/non-fungible create)` | `GetScheduledFungibleTokenCreateCall` / `GetScheduledNonFungibleTokenCreateCall` | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` | Fixed `viewGasRequirement()` (GetScheduledFungibleTokenCreateCall.java:75); pure schedule-state read. Non-fungible sibling not independently opened; spot-check before relying on this row.                                                                                                                      |
| `schedulenative`                                  | `ScheduleNativeCall`                                                             | Computable before execution | No, already via `gasCalculator.gasRequirement()`     | `gasRequirement` computed (ScheduleNativeCall.java:76-77) **before** `dispatch(...)` (ScheduleNativeCall.java:78-85), better ordering than the shared class above, but still never gated on `frame.getRemainingGas()`.                                                                                           |

#### **HTS: read-only / view calls**

All route through `gasCalculator.viewGasRequirement()` (fixed canonical price, SystemContractGasCalculator.java:154-157, min 100 gas) via shared base classes (`AbstractTokenViewCall`, `AbstractNonRevertibleTokenViewCall`, `AbstractRevertibleTokenViewCall`, `AbstractNftViewCall`, or directly). No dispatch anywhere. All `Computable before execution` (Reason column omitted since it's identical for every row).

|    **`Function`**     |      **Call class**       |     **Classification**      |    **Possibly move gas calculation to services**     |
|-----------------------|---------------------------|-----------------------------|------------------------------------------------------|
| `isKyc`               | `IsKycCall`               | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `totalSupply`         | `TotalSupplyCall`         | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `ownerOf`             | `OwnerOfCall`             | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `allowance`           | `GetAllowanceCall`        | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `defaultKycStatus`    | `DefaultKycStatusCall`    | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `defaultFreezeStatus` | `DefaultFreezeStatusCall` | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `isFrozen`            | `IsFrozenCall`            | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `symbol`              | `SymbolCall`              | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `tokenExpiry`         | `TokenExpiryCall`         | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `decimals`            | `DecimalsCall`            | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `fungibleTokenInfo`   | `FungibleTokenInfoCall`   | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `isAssociated`        | `IsAssociatedCall`        | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `tokenURI`            | `TokenUriCall`            | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `name`                | `NameCall`                | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `tokenType`           | `TokenTypeCall`           | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `isToken`             | `IsTokenCall`             | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `isApprovedForAll`    | `IsApprovedForAllCall`    | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `balanceOf`           | `BalanceOfCall`           | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `getApproved`         | `GetApprovedCall`         | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `nftTokenInfo`        | `NftTokenInfoCall`        | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `tokenInfo`           | `TokenInfoCall`           | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `customFees`          | `TokenCustomFeesCall`     | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |
| `tokenKey`            | `TokenKeyCall`            | Computable before execution | No, already via `gasCalculator.viewGasRequirement()` |

#### **HTS: state-mutating calls**

`DispatchForResponseCodeHtsCall.execute()` (DispatchForResponseCodeHtsCall.java:259-262) calls `dispatch(...)` before computing `gasRequirement` via `dispatchGasCalculator.gasRequirement(...)`.

|            **Function/Package**            |                                        **Call class**                                        |     **Classification**      |                                       **Possibly move gas calculation to services**                                       |                                                                                                                                           **Reason**                                                                                                                                           |
|--------------------------------------------|----------------------------------------------------------------------------------------------|-----------------------------|---------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `burn`                                     | `DispatchForResponseCodeHtsCall` (via `BurnTranslator`)                                      | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.BURN_FUNGIBLE/NFT` (BurnTranslator.java:101, 116).                                                                                                                                                                                                                               |
| `freeze/unfreeze`                          | `DispatchForResponseCodeHtsCall` (via `FreezeUnfreezeTranslator`)                            | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.FREEZE/UNFREEZE` (FreezeUnfreezeTranslator.java:82, 90).                                                                                                                                                                                                                         |
| `mint`                                     | `DispatchForResponseCodeHtsCall` (via `MintTranslator`)                                      | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.MINT_NFT/FUNGIBLE` (MintTranslator.java:80, 88).                                                                                                                                                                                                                                 |
| `cancelairdrops`                           | `DispatchForResponseCodeHtsCall` (via `TokenCancelAirdropTranslator`)                        | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.TOKEN_CANCEL_AIRDROP` (TokenCancelAirdropTranslator.java:94).                                                                                                                                                                                                                    |
| `update (expiry/keys)`                     | `DispatchForResponseCodeHtsCall` (via `UpdateExpiryTranslator`/`UpdateKeysCommonTranslator`) | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | Shared class; dispatch-then-price.                                                                                                                                                                                                                                                             |
| `delete`                                   | `DispatchForResponseCodeHtsCall` (via `DeleteTranslator`)                                    | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.DELETE` (DeleteTranslator.java:58, 73).                                                                                                                                                                                                                                          |
| `airdrops`                                 | `DispatchForResponseCodeHtsCall` (via `TokenAirdropTranslator`)                              | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.TOKEN_AIRDROP` (TokenAirdropTranslator.java:61, 66).                                                                                                                                                                                                                             |
| `updatetokencustomfees`                    | `DispatchForResponseCodeHtsCall` (via `UpdateTokenCustomFeesTranslator`)                     | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.UPDATE_TOKEN_CUSTOM_FEES` (UpdateTokenCustomFeesTranslator.java:79, 84).                                                                                                                                                                                                         |
| `claimairdrops`                            | `DispatchForResponseCodeHtsCall` (via `TokenClaimAirdropTranslator`)                         | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.TOKEN_CLAIM_AIRDROP` (TokenClaimAirdropTranslator.java:72, 84).                                                                                                                                                                                                                  |
| `pauses (pause/unpause)`                   | `DispatchForResponseCodeHtsCall` (via `PausesTranslator`)                                    | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.PAUSE/UNPAUSE` (PausesTranslator.java:80, 88).                                                                                                                                                                                                                                   |
| `rejecttokens`                             | `DispatchForResponseCodeHtsCall` (via `RejectTokensTranslator`)                              | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.TOKEN_REJECT_FT/NFT` (RejectTokensTranslator.java:90, 98).                                                                                                                                                                                                                       |
| `wipe`                                     | `DispatchForResponseCodeHtsCall` (via `WipeTranslator`)                                      | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.WIPE_FUNGIBLE/NFT` (WipeTranslator.java:82, 90).                                                                                                                                                                                                                                 |
| `grantrevokekyc`                           | `DispatchForResponseCodeHtsCall` (via `GrantRevokeKycTranslator`)                            | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.GRANT_KYC/REVOKE_KYC` (GrantRevokeKycTranslator.java:91, 106).                                                                                                                                                                                                                   |
| `associations`                             | `DispatchForResponseCodeHtsCall` (via `AssociationsTranslator`)                              | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `DispatchType.ASSOCIATE` (AssociationsTranslator.java:119).                                                                                                                                                                                                                                    |
| `grantapproval (classic)`                  | `ClassicGrantApprovalCall`                                                                   | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `dispatch` (ClassicGrantApprovalCall.java:68) before `gasCalculator.gasRequirement(body, DispatchType.APPROVE, senderId)` (ClassicGrantApprovalCall.java:70).                                                                                                                                  |
| `grantapproval (ERC)`                      | `ERCGrantApprovalCall`                                                                       | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `dispatch` (ERCGrantApprovalCall.java:59) before `gasRequirement` (ERCGrantApprovalCall.java:61).                                                                                                                                                                                              |
| `setapproval`                              | `SetApprovalForAllCall`                                                                      | Requires reordering         | No, already via `gasCalculator.gasRequirement()`                                                                          | `dispatch` (SetApprovalForAllCall.java:72) before `gasRequirement` (SetApprovalForAllCall.java:74-75).                                                                                                                                                                                         |
| `transfer (classic)`                       | `ClassicTransfersCall`                                                                       | Computable before execution | Yes, currently via custom `transferGasRequirement()` helper (`canonicalPriceInTinycents` + `gasRequirementWithTinycents`) | `gasRequirement` computed at ClassicTransfersCall.java:128, **before** `dispatch(...)` at ClassicTransfersCall.java:157; cost known early but still no gate.                                                                                                                                   |
| `transfer (ERC-20)`                        | `Erc20TransfersCall`                                                                         | Computable before execution | Yes, currently via custom `transferGasRequirement()` helper                                                               | Gas at Erc20TransfersCall.java:105, dispatch at Erc20TransfersCall.java:110, no gate.                                                                                                                                                                                                          |
| `transfer (ERC-721 transferFrom)`          | `Erc721TransferFromCall`                                                                     | Computable before execution | Yes, currently via custom `transferGasRequirement()` helper                                                               | Gas at Erc721TransferFromCall.java:90, dispatch at Erc721TransferFromCall.java:92, no gate.                                                                                                                                                                                                    |
| `create (all variants, incl. custom fees)` | `ClassicCreatesCall`                                                                         | Computable before execution | Yes, currently hardcoded `FIXED_GAS_COST` constant                                                                        | Static `FIXED_GAS_COST = 100_000L` (ClassicCreatesCall.java:64) known before dispatch (ClassicCreatesCall.java:133-134); a separate `feeCalculatorPriceInTinyBars` call (ClassicCreatesCall.java:112) only prices the tinybar-value surcharge, not gas; review individually when retrofitting. |

### Dependencies

#### Mirror node

- Mirror node's `eth_estimateGas` / `contract/call` simulation finds the gas limit by running the call against consensus-node execution logic (modularized services) and relying on how `INSUFFICIENT_GAS` is reported. After this change a system contract call with too little gas halts *before* `execute()`, so the failure shape (status, error message, gas used, absence of child records) must stay what the mirror node expects, otherwise its estimate can converge to a wrong value.
- The `gasRequirement` reported on the happy path must remain identical, because the mirror node's estimates for system contract calls are derived from it. We must confirm with the mirror node team that no estimation behavior depends on the old "work done, then compared" ordering.
- Needs to be informed (and ideally validated against a mirror node build) before release.

#### Execution team

- Must review and approve this ADR, since the `(Services)` sub-tasks are theirs to implement.
- Owns the other "services" packages (fees, exchange rate, and the services that would host the gas calculations), and must provide the fee-schedule-backed gas calculation for:
  - Exchange Rate
  - `isauthorized` + `isauthorizedraw`
  - Transfers (classic, ERC-20, ERC-721 `transferFrom`)
  - Create (all variants, incl. custom fees)
- Each deliverable is tracked as a separate issue (see Feature Slicing) and must keep the gas values pinned by the baseline tests unchanged.
- These deliverables do not block the security fix: the SC team closes the bug with the current gas calculations and adopts the new ones as they land.
- Consideration 1, usable before `execute()`: each new gas calculation will be called from `Call.gasRequirement(frame)` before `execute()`, so it must be side-effect free, must work from the synthetic body and current state alone (no dispatch result), and must return the same values as today.
- Consideration 2, transfers and auto-associations: the Execution team decides whether the number of auto-associations can be computed without dispatching (Open Question 4, Option 2) when they move the transfer gas calculation. Until then the association gas stays charged after the dispatch.

### Testing

#### Unit tests

- **Gas estimation happens first**
  Per call, assert the new gas-estimation method returns the expected requirement, and that the framework (`AbstractNativeSystemContract`, `CustomMessageCallProcessor`) calls it before `execute()`.
- **Insufficient gas failures**
  With `frame.getRemainingGas()` below the requirement, assert `INSUFFICIENT_GAS` is returned and `execute()` is never called: zero interactions on `dispatch(...)`, `SignatureVerifier` and state mutators. This is merged with the check above, since both assert the same ordering from two sides.
- **Insufficient gas outcome is unchanged:**
  Per call kind, assert the framework externalizes a record with status `INSUFFICIENT_GAS` and the same contract call result fields as `resultOfExecuting` produced before, without calling `execute()`.
- **SignScheduleTranslator**
  `SignScheduleTranslator` must not run signature verification during call construction.
- **Unit tests coverage**

#### HAPI tests

- **Gas calculations are not changed**
  This is the baseline that must exist before any implementation (see Feature Slicing). For every system contract function, run the call with sufficient gas and assert the exact gas used (`gasUsed` in the record) and the record contents. Run the same suite before and after the change; any difference is a regression. Cover `ClassicCreatesCall`, where the tinybar surcharge must remain a separate non-gas cost. HAPI is chosen over EVM-level tests because it is the easiest to write, run and debug.
- **Insufficient gas, end to end**
  Call each function with gas below the requirement and assert the same outcome as before the change: status `INSUFFICIENT_GAS`, the same record contents and contract call result fields (`errorMessage`, `gasUsed`, `gas`, sender, function parameters). Compare against the pre-change behavior for every call kind (dispatching, view, `ScheduleNativeCall`).
- **Reported attack shape**
  Low-gas child calls repeated up to `handle.maxFollowingRecords` must not perform unpaid work (e.g. `isAuthorized` against an account with many keys and `gasLimit: 1`).
  Include a negative control: the same test with `gasLimit: 1` must fail on the current code (the work is performed) and pass after the fix, so the test is shown to detect the vulnerability.
- **Nested calls**
  A system contract called from another contract with a forwarded gas stipend (EIP-150 63/64 rule) behaves the same, since the check now runs on the child frame.
- **Throttling / Ops Duration**
  Add a HAPI test (`opsduration` suite) that confirms a low-gas system contract call no longer consumes the ops duration budget it used to.

#### evm-functional-testing

- Check that available tests are passing

#### Execution spec tests

- These tests do not target system contracts, so they only guard compatibility; they are not a substitute for the HAPI checks.
- Check there is no regression

### Feature Slicing

#### SC team

|   **#**   |                                               **Title**                                               |                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    **Short Description**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     | **Estimation** |
|-----------|-------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------|
| 1         | HAPI baseline: gas used and insufficient-gas records are not changed + vulnerability negative control | Before any production change, add HAPI tests that pin (a) the exact `gasUsed` and record contents of every system contract function (HAS/HSS/HTS/Exchange Rate/PRNG) with sufficient gas, including `ClassicCreatesCall` tinybar surcharge; and (b) the insufficient-gas outcome per call kind (dispatching, view, `ScheduleNativeCall`, calls with `nonGasCost`): child record status and fields, contract call result (`errorMessage`, `gasUsed`, `gas`, sender, function parameters), one record kept with state rolled back, in both `RECORDS` and `BLOCKS` stream modes. Must be recorded on unchanged code and stay green through all later issues. Also add a negative control for the reported attack (a system contract call with `gasLimit: 1`, e.g. `isAuthorized` against an account with many keys): it must fail on the current code and pass after the fix, so it proves the vulnerability and the fix.                                                                                                                                                                       | 7d             |
| 2         | EVM baseline: gas used are not changed                                                                | Before any production change, add EVM tests that pin the exact `gasUsed` and record contents of every system contract function (HAS/HSS/HTS/Exchange Rate/PRNG) with sufficient gas, including `ClassicCreatesCall` tinybar surcharge;                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       | 5d             |
| 3         | Add gas-estimation method to `Call` and framework guard                                               | Add the new method to `Call`, check it in `AbstractNativeSystemContract` / `CustomMessageCallProcessor` before `execute()`. Each existing call initially delegates to its current logic. Update all fakes/test fixtures implementing `Call`. Unit tests for the guard.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       | 5d             |
| 4         | Migrate "Computable before execution" calls                                                           | Move gas estimation out of `execute()` for view and fixed-price calls (HTS views, HAS alias/allowance, `hasschedulecapacity`, `getscheduledinfo`, `schedulenative`, PRNG, Exchange Rate) and `isauthorized`/`isauthorizedraw`; `isauthorized` goes first (the reported bug). Unit tests per call.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            | 3d             |
| 5         | Migrate "Requires reordering" HTS calls                                                               | `DispatchForResponseCodeHtsCall` family, approvals, association, transfers, `ClassicCreatesCall`: compute gas before `dispatch(...)`. Unit tests per call.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   | 5d             |
| 6         | Migrate "Requires reordering" HSS and HAS calls                                                       | `DispatchForResponseCodeHssCall` (`schedulecall`, `deleteschedule`, `signschedule`), `HbarApproveCall`, `SetUnlimitedAutoAssociationsCall`. Unit tests per call.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 3d             |
| 7         | Fix `SignScheduleTranslator` construction-time verification                                           | Move `getKeyForSignSchedule` signature verification from call construction into `execute()`, after the gas check. Unit tests.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                | 3d             |
| 8         | HAPI tests: attack shape, nested, Ops Duration                                                        | End-to-end tests for the reported attack (low-gas child calls up to `handle.maxFollowingRecords`), nested calls with forwarded gas, and the `opsduration` check.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 3d             |
| 9         | Run evm-functional-testing and execution spec tests                                                   | Build a local network with the change, confirm available evm-functional-testing suites and the relevant EEST forks pass with no new failures against the skip list.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          | 2d             |
| 10        | Investigate records that differ after the change                                                      | After the implementation, find cases like the `ClassicCreatesCall` `nonGasCost` / `amount` one, where the record of an insufficient-gas call differs from the baseline of issue 1. Compare per call kind, fix or document each difference. Known cases (HAS baseline): the child record of an insufficient-gas call (`INSUFFICIENT_GAS` child status, `errorMessage` `INSUFFICIENT_GAS`) has a different shape per call kind. (1) Dispatching calls (`hbarApprove`, `setUnlimitedAutomaticAssociations`): `gasUsed` is the requirement, plus `gas` (remaining) and `functionParameters`. (2) Non-dispatching calls (alias functions, `isAuthorized`, `hbarAllowance`): `gasUsed` is the requirement and the sender is set, but there is no `gas` or `functionParameters`. (3) `isAuthorizedRaw`, which checks gas inside `execute`: `gasUsed` is the remaining gas and not the requirement (it changes with the gas limit), and the call result output is the text `INSUFFICIENT_GAS`. A framework-built record must reproduce the shape of each kind, or the difference must be documented. | 3d             |
| **Total** |                                                                                                       |                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              | **39d**        |

#### Execution team

Independent of the security fix and of one another. Each must keep the issue 1 baseline unchanged.

| **#** |                              **Title**                               |                                                     **Short Description**                                                     |
|-------|----------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| 11    | Exchange Rate: move gas calculation to services                      | Replace `ContractsConfig.precompileExchangeRateGasCost()` with a services-backed calculation.                                 |
| 12    | `isauthorized` + `isauthorizedraw`: move gas calculation to services | Move per-key / per-signature pricing off `HederaGasCalculatorImpl` unit costs to a fee-schedule-backed calculation.           |
| 13    | Transfers: move gas calculation to services                          | Replace the static `ClassicTransfersCall.transferGasRequirement()` helper with a fee-schedule-backed calculation in services. |
| 14    | Create: move gas calculation to services                             | Replace hardcoded `FIXED_GAS_COST` for all create variants, incl. custom fees.                                                |

## Open Questions

1. Are the "Gas calculations are not changed" tests HAPI tests or EVM tests (evm-functional-testing)?
   1. **HAPI tests**
      - Easiest to write, run and debug: runs in-process or against a local node from this repository, in the same PR as the change.
      - Fast feedback and the baseline can be updated in the same PR when a gas price changes on purpose (gas calculations change from time to time).
      - Runs before and after each issue without extra infrastructure, which suits the "baseline first" slicing.
   2. **EVM tests (evm-functional-testing)**
      - Tests the full scope, including mirror node gas estimation (`eth_estimateGas`) and the relay, which is what real users hit.
      - Closer to real client behavior, so it catches differences in how failures are surfaced.
   3. **✅ Both, HAPI tests (gas used + insufficient-gas records) and EVM tests (gas used)**
      1. ⁉️ How to support **EVM tests** when other team implementing changes in fees?
2. How does the framework create the `INSUFFICIENT_GAS` record without the dispatch?
   - **What happens today.**
     - `resultOfExecuting` runs `call.execute(frame)`, so `dispatch(...)` has already created a child record builder and applied its state changes inside the frame's savepoint.
     - It then overwrites that builder's status with `INSUFFICIENT_GAS` and sets the insufficient-gas contract call result. `completeSystemContract` halts the frame afterwards.
     - The frame's `ProxyWorldUpdater` is created through `updater()`, which calls `operations().begin()` (creates a savepoint). `revert()` calls `operations().revert()`, which calls `savepointStack().rollback()`. On rollback, `REVERSIBLE` builders keep their record, have their side-effect fields nulled, and only `SUCCESS` statuses become `REVERTED_SUCCESS`. `INSUFFICIENT_GAS` is not a success status, so it is kept.
     - So the dispatch's state changes are rolled back and the record stays with status `INSUFFICIENT_GAS`, provided the EVM calls `revert()` on the halted frame.
   - **✅ Option A: the framework creates the record itself (no dispatch).**
     - `SystemContractOperations.externalizePreemptedDispatch(syntheticBody, status, functionality)` already creates a reversible child record builder with the signed tx and a given status, without dispatching. `ClassicTransfersCall`, `ClassicCreatesCall` and `PrngSystemContract` already use it for preempted dispatches.
     - The framework would call it with `INSUFFICIENT_GAS`, then set the insufficient-gas contract call result as `resultOfExecuting` does today. The `Call` needs to expose the synthetic body and `HederaFunctionality`. `DispatchForResponseCodeHtsCall` already holds `syntheticBody`.
     - Open point: a record from a real dispatch carries fields that a preempted record may not (for example the transaction id and other fields set by the dispatch machinery). The two records must be compared in a HAPI test to see whether anything observable differs.
   - **Option B: the gas-estimation step creates the `recordBuilder` and `execute()` reuses it in the dispatch.**
     - Not supported by the current API: `SystemContractOperations.dispatch(...)` calls `context.dispatch(subDispatch(...))`, which creates its own builder, and there is no parameter to pass an existing one. It would need a change in `HandleContext` / `hedera-app`, which is outside the SC team.
     - It makes gas estimation create a record, so it is no longer side-effect free. On the sufficient-gas path a pre-created builder would also add an extra child record (counting towards `handle.maxFollowingRecords` and changing record order) unless it were removed or reused, which risks changing the happy path.
   - **Recommendation:** Option A, since it reuses an existing API and keeps gas estimation side-effect free.
3. Where does the gas check live for all system contracts, including `ExchangeRateSystemContract` and `PrngSystemContract`?
   - **What happens today.** `CustomMessageCallProcessor.doExecuteSystemContract` calls `HederaSystemContract.computeFully` and, once it returns, `completeSystemContract` compares `frame.getRemainingGas()` with the reported `gasRequirement` and halts with `INSUFFICIENT_GAS`. That halt is the only real check for every contract. There are two groups of contracts:
     - `ExchangeRateSystemContract` and `PrngSystemContract` extend `AbstractFullContract` and override `computeFully` directly. They do not use `Call`, so a method on `Call` does not reach them. Their gas is a config value or a pricing lookup computed on the first line, and the work is cheap, but the check still happens after it. `PrngSystemContract` also creates its child record before the check.
     - `HasSystemContract`, `HssSystemContract`, `HtsSystemContract` and the CLPR verifier contracts extend `AbstractNativeSystemContract`. `resultOfExecuting` runs `call.execute(frame)` and computes `insufficientGas` only for record/receipt-status bookkeeping. The halt is still done by `completeSystemContract`.
   - **Option 1: make Exchange Rate and PRNG native contracts with `Call`s.**
     - Both would extend `AbstractNativeSystemContract` (instead of `AbstractFullContract`) and each would get a `Call`. The new guard in the native path then covers them.
     - Pros: a single guard point for all contracts; they get the new `Call` contract (`gasRequirement`, `execute(frame, gasRequirement)`) like everything else.
     - Cons: the largest change for the two smallest contracts; it needs a translator/attempt for each, and risks changing the records, especially PRNG, which creates its own record and has special handling. `completeSystemContract` cannot be removed: it does the halt and the gas deduction for every contract, and the CLPR verifier contracts and any future `HederaSystemContract` still go through it.
   - **Option 2: implement `AbstractFullContract.gasRequirement(Bytes, MessageFrame)` for all the contracts. One guard in the framework, driven by a hook on every contract.**
     - Add `gasRequirement(Bytes input, MessageFrame frame)` to `AbstractFullContract`. Exchange Rate and PRNG implement it with their current logic. `AbstractNativeSystemContract` implements it by finding the `Call` and returning `Call.gasRequirement(frame)`.
     - `CustomMessageCallProcessor.doExecuteSystemContract` checks it before `computeFully`, and the insufficient-gas outcome is built there (the part of `resultOfExecuting` that handles insufficient gas moves into the framework).
     - Pros: one guard and one place that externalizes the insufficient-gas outcome for all contracts; no change to how Exchange Rate and PRNG are built.
     - Cons: for native contracts the `Call` must be found twice (in the hook and in `computeFully`) unless it is cached between the two, and some translators do expensive work when the `Call` is built (see `SignScheduleTranslator`); the check moves from `completeSystemContract` to before `computeFully`, which changes the order of the existing code for every contract, so it is the riskiest option for the baseline tests.
   - **Option 3: a separate check for Exchange Rate and PRNG only.**
     - Native contracts keep the guard from the main decision (inside `AbstractNativeSystemContract`). Exchange Rate and PRNG get their own check before their work: in their `computeFully`, or through a small default hook on `HederaSystemContract` called by `doExecuteSystemContract`.
     - Pros: the smallest change; the baseline of the native contracts is untouched; Exchange Rate and PRNG are covered by two small edits.
     - Cons: two guard implementations for two groups of contracts, so a new non-native contract can forget it. A check in `HederaSystemContract.computeFully` itself does not work, because that is only the default implementation and both contracts override it. It has to be in each override or in `doExecuteSystemContract`.
   - **Recommendation:** Option 3 for now, through a hook on `HederaSystemContract` with a migration default (as for `Call`) that `doExecuteSystemContract` calls before `computeFully`; revisit Option 2 once all calls are migrated, if one guard point is still wanted.
4. How is the auto-association gas of transfers handled, given it is only known after the dispatch?
   - **What happens today.** `ClassicTransfersCall`, `Erc20TransfersCall` (`transfer` / `transferFrom` on fungible tokens) and `Erc721TransferFromCall` all do the same in `execute`:
     - Compute `transferGasRequirement(...)` before the dispatch, from the synthetic body alone.
     - Dispatch, then add `autoAssociationGasRequirement(frame, recordBuilder, gasCalculator)` to the gas requirement. It reads `recordBuilder.getNumAutoAssociations()`, which only exists after the dispatch, and charges `numAutoAssociations * canonicalGasRequirement(ASSOCIATE)`, only when `unlimitedAutoAssociationsEnabled` is on.
     - `completeSystemContract` then compares the full figure (base plus associations) with the remaining gas.
     - So the final gas of these calls depends on the dispatch result, which conflicts with the driver "Must not require dispatching to learn its gas cost". Only the base part is computable before the dispatch.
   - **Option 1: the estimate is a lower bound, and the association part is charged after the dispatch.**
     - `gasRequirement(frame)` returns the base `transferGasRequirement`, and the framework guard checks that. `execute` adds the association gas after the dispatch, and the final check in `completeSystemContract` stays.
     - Pros: gas values do not change; smallest change; no dependency on the Execution team.
     - Cons: the contract of `gasRequirement` becomes "minimum known before `execute`" instead of exact. A caller that pays the base but not the associations still gets the dispatch run; that work is bounded by the size of the transfer list, which the base price already scales with. On an insufficient-gas halt below the base, the record's `gasUsed` is the base only, while today it is base plus associations, which is another case of records that differ (Feature Slicing, issue 10).
   - **Option 2: compute the number of auto-associations without dispatching. (up to the Execution team to decide)**
     - Inspect the transfer list before the dispatch: which receivers would be auto-associated.
     - Pros: the estimate is exact, there is no residual unpaid work, and `gasUsed` on an insufficient-gas halt does not change.
     - Cons: it duplicates logic of the transfer handler, which lives in the services packages. It is up to the Execution team to decide whether this is possible, when they move the transfer gas calculation to a fee-schedule-backed calculation in services (Feature Slicing, issue 13). It adds state reads before the dispatch.
   - **Recommendation:** Option 1 for the security fix, with the "lower bound" wording in the contract of `gasRequirement` and these three calls listed explicitly; Option 2 only if the Execution team finds it possible as part of issue 11.
5. If this implementation goes to the public `main` branch and ships with a regular release cycle, adding negative security scenario tests there can be dangerous, because the tests would reveal the vulnerability before the fix is released.
   - Proposal: prepare these tests locally and push them to the public branch after the release.
