# Plan: HAPI baseline function tests (issue 1)

## Ground rules

- No negative or attack tests for now, only function tests that pin today's behaviour.
- Every test makes a real contract call that reaches the target system contract.
- The baseline is recorded on unchanged code.

## Decisions

- **Calls go through a contract everywhere.** No direct top-level calls to a system contract address for now.
- **Stream mode:** `BLOCKS` only (the default). `RECORDS` is being deprecated and is not covered.
- **Two cases per function.** One insufficient-gas case and one success case with `ENOUGH_GAS` (2,000,000).
  - The insufficient case uses a gas limit just below what the system contract needs, so the child record is `INSUFFICIENT_GAS`. Cases where the call fails only in the calling contract (a parent-only failure, or a `REVERTED_SUCCESS` child) are not recorded.
  - No boundary success case: a change of the gas charged shows in the `ENOUGH_GAS` record already. Whether the new `gasRequirement` equals the charge is checked by the tests of the new method, not here.
- **Masks.** `OUTPUT` for results that differ from run to run (keys, addresses). `CALL_DATA_GAS` where entity addresses are in the call data (the gas that depends on its zero bytes: the child `gas`, and the parent `gasUsed` and transfers). The child `gasUsed` is always kept.
- **Shared harness.** `ENOUGH_GAS`, `withOps`, `sweep` and the masks live in `GasBaseline`.
- **HTS uses one wrapper contract, `HtsGasBaselineContract`,** instead of reusing the existing test contracts (about 10 for the views alone).
  - **Shape:** plain pass-through functions that return the response code and the result, with no `require` and no logic, so the parent overhead is small and constant. Classic functions are non-view and call `IHederaTokenService` at `0x167`. The ERC-20, ERC-721 and HRC-719 functions call the token address and are declared `view`.
  - **Scope:** `0x167` functions only. The `0x16c` variants come later.
  - **Later phases** add their functions (mint, burn, transfer, associate, create) to the same contract. If it gets too big, a second HTS contract is the fallback.
  - **Build:** compiled with `solc 0.8.29 --via-ir --optimize --bin --abi`, and the `.sol`, `.bin` and `.json` are committed. The bytecode defines the baselines, so it is not shared with other tests, and a recompile with another compiler version means re-recording.
  - HAS and HSS keep their existing contracts, they use one to four each.
- **One `@HapiTest` per function.** So one failing function does not hide the others, and a test does not depend on the order of the others. A function that changes state its record shows (the total supply, frozen, KYC, paused) has a token of its own: the burns, and the token management functions (wipe, freeze, unfreeze, revoke KYC, grant KYC, pause, unpause).
- **HTS is done in parts.** 3a (views) first, then 3b to 3e. A limited set of the most important functions per part is acceptable first.

## What the harness records, per function

- **Sufficient gas:** `gasUsed` and the full record snapshot (parent and child records), with timestamps, hashes and fees masked.
- **Gas-shape variants:** some gas depends on input (number of keys for `isAuthorized`, custom fees and lazy creation for transfers, the unlimited auto-association flag). Each function gets several cases,
  so more than one shape is pinned.
- **Sufficient-gas failure case:** one case per dispatching function that fails with a bad input but has enough gas. A failed call is still charged, so its `gasUsed` is pinned too.
- **Insufficient gas:** a short gas-limit sweep across the boundary, the snapshot of the records, and a check that state rolled back.
- **Stream modes:** `RECORDS` and `BLOCKS`.
- **Storage:** follows the `FailureCharacterizationSuite` / `CallResultsSnapshot` convention (check how it sets gas first).

## Coverage checklist

A table that maps every function in the ADR's Per Function Details to its test. Each phase ticks its functions off, so nothing is missed.

## Phases

### 1. HAS + harness

- Functions: `hbarAllowance`, `hbarApprove`, `getEvmAddressAlias`, `getHederaAccountNumAlias`, `isValidAlias`, `isAuthorized`, `isAuthorizedRaw`, `setUnlimitedAutoAssociations`.
- Calling contract: `HRC632Contract` and the existing HAS test contracts.
- Reuse the setup of `IsAuthorizedTest`, `AliasTest`, `HbarAllowanceApprovalTest` and `HRCSetUnlimitedAutoAssociationsTest`.
- Start with the harness and `isAuthorizedRaw`, then the other seven.
- **Proxy overloads:** `hbarAllowance(address)` and `hbarApprove(address,int256)` are called on the address of the account (the `IHRC632` ABI, paid by the account, as `setUnlimitedAutomaticAssociations`). Child `gasUsed` 1,200 and 705,424; insufficient limits 22,300 and 726,500 (parent and child `INSUFFICIENT_GAS`).

### 2. HSS

- Functions: `schedulecall` (all variants), `deleteschedule`, `signschedule` (including `authorizeSchedule`), `hasschedulecapacity`, `getscheduledinfo`, `schedulenative`.
- Calling contracts: the existing schedule test contracts.
- Covers `ScheduleNativeCall`, which has its own insufficient-gas handling.
- **Added:** `getScheduledCreateNonFungibleTokenInfo` (through `GetScheduleInfo`, a scheduled NFT create; child `gasUsed` 1,200, limit 27,000), and `signSchedule()` called on the address of the schedule (the `IHRC755` ABI, paid by the account whose signature the scheduled transfer needs, with full signature prefixes; child `gasUsed` 15,284, limit 36,000).
- **`hasScheduleCapacity`:** a view with no child record, called with `staticcall`. After the system contract halts, the calling contract keeps only 1/64 of its gas and runs out too, so the insufficient case (25,800, which leaves the system contract 1,131 gas of the 1,200 it needs) is a parent-only `INSUFFICIENT_GAS`, as for Exchange Rate. It needs 27,003.

### 3. HTS

- **3a. Views:** `isToken`, `name`, `symbol`, `totalSupply`, `ownerOf`, `tokenInfo` and the rest. Fixed-price, no dispatch.
- **3b. Dispatching state changes:** `mint`, `burn`, freeze/unfreeze, kyc, pause, wipe, delete, update, approvals, associate/dissociate (the `DispatchForResponseCodeHtsCall` family).
  - **First pass (done, `HtsSupplyAndApprovalGasBaselineTest`, 12 functions):** `mintToken` (fungible and NFT), `burnToken` (fungible and NFT), `associateToken`, `dissociateToken`, `approve`, `approveNFT`, `setApprovalForAll`, ERC-20 `approve`, ERC-721 `approve` and `setApprovalForAll`. The wrapper contract is the supply key of the tokens (a contract-id key) and the owner of the approved token and serial.
  - **Second pass, token management (done, `HtsTokenManagementGasBaselineTest`, 9 functions):** `wipeTokenAccount`, `wipeTokenAccountNFT`, `freezeToken`, `unfreezeToken`, `revokeTokenKyc`, `grantTokenKyc`, `pauseToken`, `unpauseToken`, `deleteToken`. The wrapper contract is the freeze, KYC, pause and wipe key. The admin key of the token to delete is a threshold key (regular key or contract), because setting an admin key needs its signature. The calls run in an order that keeps them valid (freeze before unfreeze, revoke before grant, pause before unpause). All need about 40,000 gas, with a child `gasUsed` of 15,284.
  - **Third pass, token updates (done, in `HtsTokenManagementGasBaselineTest`, 3 functions):** `updateTokenInfo`, `updateTokenExpiryInfo`, `updateTokenKeys`. They use a token whose admin key is the same threshold key, and `updateTokenKeys` sets the wrapper contract as the supply key, so no other signature is needed. The expiry is set from the current time plus the default expiry plus 200 seconds: it has to be later than the current one, and at most `entities.maxLifetime` (8,000,001 seconds) from now, otherwise the child record is `INVALID_EXPIRATION_TIME`. Limits: 46,000, 40,000 and 43,500, all with a child `gasUsed` of 15,284.
  - **3b is complete** (24 functions). The `0x16c` variants (`updateTokenKeys` with metadata, and the others) come later.
  - **Shape:** the insufficient case is a parent `CONTRACT_REVERT_EXECUTED` with a child `INSUFFICIENT_GAS`. The window is narrow: just above it the child is `REVERTED_SUCCESS`, so the limits sit a little below the first success. The child `gasUsed` is the gas the system contract needs (15,284 for fungible mint and both burns, 282,889 for NFT mint, 705,424 for associate, dissociate and the approvals).
  - **Masks:** `CALL_DATA_GAS` on all, `LOGS` on the approvals (the approval event holds entity numbers).
  - **Finding:** the system contract implements `approveNFT(address,address,uint256)`, while `IHederaTokenService.approveNFT` has an `int64` serial, so the wrapper declares the `uint256` form.
- **3c. Transfers:** classic, ERC-20 `transfer`/`transferFrom`, ERC-721 `transferFrom`. Includes the auto-association gas case (Open Question 4).
  - **Done, `HtsTransferGasBaselineTest` (18 calls, 39 baselines in `gas-baseline/hts/transfers/`):** classic `cryptoTransfer` (V1, and V2 with hbar), `transferTokens`, `transferToken`, `transferNFTs`, `transferNFT`, `transferFrom`, `transferFromNFT`, ERC-20 `transfer` and `transferFrom`, ERC-721 `transferFrom`, and three auto-association transfers (classic `transferToken`, ERC-20 `transfer`, ERC-721 `transferFrom`). The wrapper contract is the sender, or the spender of an allowance of another account.
  - **Shape of the plain transfers:** the same as in 3b (parent `CONTRACT_REVERT_EXECUTED`, child `INSUFFICIENT_GAS` with `gasUsed` 15,284). They need 41,500 to 50,500 gas.
  - **Auto-association (Open Question 4):** the receiver has unlimited auto-associations and is not yet associated. The child `gasUsed` of the insufficient cases is 719,300 (the base price plus the association), at any gas limit, because the association is charged after the dispatch. There are three cases for each: a low limit (parent `INSUFFICIENT_GAS`, 27,000 for the classic call and 28,500 for the ERC calls, whose wrapper needs more gas before the call), a limit near the total (755,000, parent `CONTRACT_REVERT_EXECUTED`), and `ENOUGH_GAS`. The low case is the one that changes if the association gas is not charged after the dispatch (Option 1 of the ADR): the child `gasUsed` would be the base price only.
  - **Custom fees (classic calls only, the ERC calls do not price them):** `transferToken` of a token and `transferNFT` of an NFT with a fixed hbar fee. The price is its own (child `gasUsed` 29,368, against 15,284), and they need about 55,000 gas.
  - **Lazy creation:** `cryptoTransfer` V2 of hbar, and `transferToken`, to an address that has no account yet. The child `gasUsed` is 705,706 for hbar and 1,409,722 for the token (the creation plus the association). The insufficient record has a third record, the account creation, with status `REVERTED_SUCCESS` and `gasUsed` 0: the account is created before the gas is checked, and then reverted with the parent. This is the one place where a `REVERTED_SUCCESS` record is expected in an insufficient case, the child of the system contract itself is `INSUFFICIENT_GAS`.
- **3d. Create:** all variants, including custom fees. Covers `nonGasCost` and the preempted path.
  - **Done, `HtsCreateGasBaselineTest` (6 calls, 12 baselines in `gas-baseline/hts/create/`):** `createFungibleToken`, `createFungibleTokenWithCustomFees`, `createNonFungibleToken`, `createNonFungibleTokenWithCustomFees` (the `0x167` V1 selectors, which are the ones of `IHederaTokenService`), and two preempted dispatches. The wrapper contract is the treasury, auto-renew account, supply key and fee collector, and the calls are payable (30 hbar).
  - **Shape:** the gas is a fixed 100,000 (the child `gasUsed`), and the call needs about 164,000 to 174,000 gas in total. The child record of an insufficient-gas call has `amount` = the non-gas cost: 992,899,999 tinybar, and 1,992,899,999 with custom fees. This is the `ClassicCreatesCall` `amount` case that ADR issue 10 expects to differ after the change. The record of a creation that is rolled back for lack of gas has the dispatched token creation as a `REVERTED_SUCCESS` record, as in the lazy-creation transfers.
  - **Preempted dispatches** (the record is made without dispatching): a call with too little value (child `INSUFFICIENT_TX_FEE`) and a key entry that selects no key (child `INVALID_KEY_ENCODING`). The parent is `SUCCESS`, because the wrapper does not check the response code. For them the `amount` of the insufficient-gas record is 0, not the non-gas cost. These two are failing calls, an exception to the rule of no negative tests: they pin the records that the change has to build without the dispatch.
  - **Not covered:** the V2 and V3 selectors (other struct types, the same price) and the `0x16c` variants.
- **3e. Redirect and airdrops:** `redirectForToken` (the ERC/HRC entry points), airdrop, cancel, claim and reject.
  - **Done, `HtsAirdropGasBaselineTest` (14 calls, 28 baselines in `gas-baseline/hts/airdrops/`):**
    - At `0x167`: `airdropTokens` (a fungible token, an NFT, and a fungible token to an account with free auto-associations), the batch `cancelAirdrops`, `claimAirdrops` and `rejectTokens`, and `redirectForToken` (the call data of `name()`, and of `approve`).
    - At the address of the token: HRC-904 `cancelAirdropFT`, `cancelAirdropNFT`, `claimAirdropFT`, `claimAirdropNFT`, and `rejectTokenFT` and `rejectTokenNFTs`.
  - **Setup:** the wrapper contract sends the airdrops it cancels (and pays their fee, so it is funded with hbar), receives the airdrops it claims, and owns the tokens it rejects. All other calls use one fungible token and one NFT collection (a serial for each function). Each function has a receiver of its own (and each fungible claim a sender of its own), so the pending airdrops do not share a sender, receiver and token. The claims are airdropped before the contract is associated with the tokens (otherwise they would not be pending). Rejecting a fungible token rejects the whole balance, and an account cannot reject the same token twice (the second rejection fails with `INSUFFICIENT_TOKEN_BALANCE`, even after a refund), so the two functions that reject one have a fungible token of their own. Each function is its own `@HapiTest`, so one failure does not hide the others.
  - **Shape:** the same as in 3b (parent `CONTRACT_REVERT_EXECUTED`, child `INSUFFICIENT_GAS`). Child `gasUsed` is 15,284, except `rejectTokens` (26,551) and the redirects (1,200 for `name()`, 705,424 for `approve`). They need 41,000 to 56,000 gas, the redirect of `approve` 744,000, and the redirect of `name()` 28,500, which has a `REVERTED_SUCCESS` child just below that, as the views do.
  - **Wrapper:** `redirectForToken` returns the result of the redirected call as it is, not the `(responseCode, result)` of the interface, so the wrapper calls it with a low-level call.
  - **Not covered:** the `0x16c` variants, and the airdrops that need more than one pending record.
- **3f. The `0x167` functions left out of 3a to 3e (9 functions, 18 baselines):**
  - **Classic views** (in `HtsViewGasBaselineTest`): `allowance(token,owner,spender)`, `getApproved(token,serial)` and `isApprovedForAll(token,owner,operator)`. The serial of `getApproved` is a `uint256` in the system contract (not `int64` as in `IHederaTokenService.sol`), so the wrapper uses a local interface. The usual shape of the views.
  - **Associations** (in `HtsSupplyAndApprovalGasBaselineTest`): `associateTokens` and `dissociateTokens` (two tokens each, so the child `gasUsed` is 1,409,649; they need 1,458,000 gas) and HRC-719 `associate()` and `dissociate()` at the address of the token (child `gasUsed` 705,424; they need about 744,000 and 746,000). Each function has tokens of its own.
  - **Custom fees** (in `HtsTokenManagementGasBaselineTest`): `updateFungibleTokenCustomFees` and `updateNonFungibleTokenCustomFees` (child `gasUsed` 15,284; they need about 45,500 and 46,000). The wrapper is the fee schedule key; their fees have `int64` fields, so the wrapper uses a local interface.
  - **Not covered:** `updateNFTsMetadata` (it exists only at `0x16c`), the other `0x16c` variants, and the V2 and V3 selectors.
  - **Wrapper:** adding functions to the wrapper changes the gas of its own selector dispatch, which moved the window of `isKyc` (its insufficient limit went from 26,000 to 26,250, and its baseline was re-recorded). Re-run all the baseline classes after a change of the wrapper.

### 4. Other contracts

- **Exchange Rate and PRNG (they don't go through `Call`, see Open Question 3). Done, `ExchangeRateAndPrngGasBaselineTest` (3 calls, 6 baselines in `gas-baseline/exchange-rate/` and `gas-baseline/prng/`):** `tinycentsToTinybars` and `tinybarsToTinycents` at `0x168`, and `getPseudorandomSeed` at `0x169`, through the existing contracts `ExchangeRatePrecompile` (`approxUsdValue()` converts the value sent to tinycents, and `gatedAccess()` converts its toll of 1 cent to tinybars in a modifier, so both calls send 1 hbar) and `PrngSystemContract` (`getPseudorandomSeed()`). The returned values and the pseudorandom bytes of the record are masked (`Mask.OUTPUT`).
  - **Exchange Rate:** the price is the configuration value `precompileExchangeRateGasCost` (100), and the call has no child record. The insufficient case (24,435 for `approxUsdValue`, which needs 24,762, and 26,618 for `gatedAccess`, which needs 26,931) is a parent record with `INSUFFICIENT_GAS` and `gasUsed` equal to the gas limit. The record cannot show which ran out (the calling contract runs out right after the system contract halts), so the limits were checked with a temporary print of the remaining gas: `0x168` gets 99 of the 100 it needs. The earlier limits (24,730 and 26,900) left it 377 and 389 gas, so only the calling contract ran out.
  - **PRNG:** the call has a child record (13,875 gas, the canonical price). In the insufficient case (38,000; it needs 38,315) the parent is `CONTRACT_REVERT_EXECUTED` and the child is `REVERTED_SUCCESS`, not `INSUFFICIENT_GAS`: the contract creates the record, with the pseudorandom bytes, before the gas check, and the revert of the parent rolls it back. This is the record that changes when the check moves before the work.
  - **Not covered:** PRNG called with a value, and a call with an invalid selector.
- **Not supported:** CLPR (`0x16e`) and the verifier contracts (`0x16f` Besu QBFT, `0x170` Sei, `0x171` Ethereum, `0x173` Canton) are not covered.

## Order of work in each phase

1. List the functions from the matching Per Function Details table.
2. Pick the existing test contract and setup for each function.
3. Write the tests using the harness, including the gas-shape variants and the failure case.
4. Run them on unchanged code and commit the baseline.
5. Tick the functions off in the coverage checklist.
