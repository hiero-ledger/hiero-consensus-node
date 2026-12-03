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

### 2. HSS

- Functions: `schedulecall` (all variants), `deleteschedule`, `signschedule` (including `authorizeSchedule`), `hasschedulecapacity`, `getscheduledinfo`, `schedulenative`.
- Calling contracts: the existing schedule test contracts.
- Covers `ScheduleNativeCall`, which has its own insufficient-gas handling.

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
- **3e. Redirect and airdrops:** `redirectForToken` (the ERC/HRC entry points), airdrop, cancel, claim and reject.

### 4. Other contracts

- Exchange Rate and PRNG (they don't go through `Call`, see Open Question 3).

## Order of work in each phase

1. List the functions from the matching Per Function Details table.
2. Pick the existing test contract and setup for each function.
3. Write the tests using the harness, including the gas-shape variants and the failure case.
4. Run them on unchanged code and commit the baseline.
5. Tick the functions off in the coverage checklist.
