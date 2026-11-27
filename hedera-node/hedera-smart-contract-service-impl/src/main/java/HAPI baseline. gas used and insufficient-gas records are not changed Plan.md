# Plan: HAPI baseline function tests (issue 1)

## Ground rules

- No negative or attack tests for now, only function tests that pin today's behaviour.
- Every test makes a real contract call that reaches the target system contract.
- The baseline is recorded on unchanged code.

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
- **3c. Transfers:** classic, ERC-20 `transfer`/`transferFrom`, ERC-721 `transferFrom`. Includes the auto-association gas case (Open Question 4).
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
