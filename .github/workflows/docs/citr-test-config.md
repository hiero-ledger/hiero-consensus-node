# CITR Environment Configuration

## Overview

This document outlines the configuration settings for the CITR (Continuous Integration Test & Release) environment used
in our workflows. The CITR environment is designed to facilitate automated testing and deployment processes.

There are several test suites that are run in the CITR environment, each with its own configuration settings. The main
test suites include:

| Test Suite  |             Name              |                                             Description                                             | Automated |
|-------------|-------------------------------|-----------------------------------------------------------------------------------------------------|-----------|
| MATS        | Minimal Acceptable Test Suite | Basic functional checks against main branch when changes are made                                   | X         |
| XTS         | Extended Test Suite           | Longer functional tests run on a scheduled basis                                                    | X         |
| SDCT        | Single Day Canonical Tests    | Long established transaction loads by transaction types to measure E2E latency                      | X         |
| SDPT        | Single Day Performance Tests  | Unthrottled high TPS tests with large states to evaluate throughput capability                      | X         |
| SDLT        | Single Day Longevity Tests    | Production throttled mixed TPS load to test network stability                                       | X         |
| MDLT        | Multi Day Longevity Tests     | Production throttled mixed TPS load over many days to test long term network stability              | X         |
| Shortgevity | Short Longevity Tests         | Production throttled mixed TPS load with reconnects on a mainnet-like environment over several days |           |

## Resource Allocation

SDPT, SDLT, and MDLT acquire their Kubernetes environments from [Chewie](https://github.com/swirldslabs/chewie), the
compute allocation service. Instead of running against a pre-provisioned cluster asset, these suites request the shape
of environment they need and Chewie provisions a namespace for the duration of the run, then reclaims it.

See [Chewie Resource Allocation](chewie.md) for the configuration files, secrets, and workflow chain involved.

## MATS

### Purpose

MATS (Minimal Acceptable Test Suite) runs as many functional tests as possible while staying under 30 minutes of
runtime. Test suites are broken out into multiple parallel jobs to maximize the number of tests that can be run within
the time constraint. The time limit for MATS is critical because it is also run on PRs as a required gate.

### Environment

- MATS runs inside self-hosted github runners on every *push* to the **default branch** (`main`).
- MATS is expected to complete within 30 minutes of the test suite starting.
- MATS has an equivalent set of tests that run in PRs against feature branches triggered on *pull_request* events.

### Workflows

- MATS is triggered by the [300: [FLOW] Build Application](/.github/workflows/300-flow-build-application.yaml) workflow.
- The PR Check equivalent checks are triggered by
  the [600: [FLOW] PR Checks](/.github/workflows/600-flow-pull-request-checks.yaml) workflow.
- MATS Dry-Run is triggered manually via the [000: [USER] CITR MATS Dry Run](/.github/workflows/000-user-dry-run-mats-suite.yaml)
  workflow.

### Included Tests

|                       Test Name                        |                                             Workflow                                             |                                                   Required Parameters                                                   |                                               Required Workflow Secrets                                               | Precursor Steps |
|--------------------------------------------------------|--------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------|-----------------|
| MATS - Compile and Spotless Check                      | [802: [CALL] Compile And Spotless](/.github/workflows/802-call-compile-and-spotless-check.yaml)  | `ref: <commit-sha>`                                                                                                     | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                |                 |
| MATS - Unit Tests                                      | [803: [CALL] Exec Unit Tests](/.github/workflows/803-call-execute-unit-tests.yaml)               | `ref: <commit-sha>`                                                                                                     | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`<br/>`codacy-project-token`<br/>`codecov-token` | build           |
| MATS - Integration Tests                               | [804: [CALL] Exec Integration Tests](/.github/workflows/804-call-execute-integration-tests.yaml) | `ref: <commit-sha>`<br/>`enable-network-log-capture: true`                                                              | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Misc)                               | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-misc: true`<br/>`enable-network-log-capture: true`                           | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Misc Records, Crypto & Misc Serial) | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-misc-records-crypto-and-serial: true`<br/>`enable-network-log-capture: true` | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Token & Time Consuming)             | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-token-and-time-consuming: true`<br/>`enable-network-log-capture: true`       | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Simple Fees & ND Reconnect)         | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-simple-fees-and-nd-reconnect: true`<br/>`enable-network-log-capture: true`   | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Atomic Batch)                       | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-atomic-batch: true`<br/>`enable-network-log-capture: true`                   | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Smart Contracts & ISS)              | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-smart-contract-and-iss: true`<br/>`enable-network-log-capture: true`         | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (Restart)                            | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-restart: true`<br/>`enable-network-log-capture: true`                        | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - HAPI Tests (State Throttling)                   | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `ref: <commit-sha>`<br/>`enable-hapi-tests-state-throttling: true`<br/>`enable-network-log-capture: true`               | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - Otter Tests                                     | [808: [CALL] Exec Otter Tests](/.github/workflows/808-call-execute-otter-tests.yaml)             | `ref: <commit-sha>`<br/>`enable-fast-otter-tests: true`<br/>`enable-network-log-capture: true`                          | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - Dependency (Module Info)                        | [809: [CALL] Dependency Module Chk](/.github/workflows/809-call-dependency-module-check.yaml)    | `ref: <commit-sha>`                                                                                                     | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - Docker Determinism                              | [822: [CALL] Verify Docker Build](/.github/workflows/822-call-verify-docker-determinism.yaml)    | `ref: <commit-sha>`                                                                                                     | `gradle-cache-username`<br/>`gradle-cache-password`                                                                   | build           |
| MATS - Gradle Determinism                              | [823: [CALL] Verify Gradle Build](/.github/workflows/823-call-verify-gradle-determinism.yaml)    | `ref: <commit-sha>`                                                                                                     | `gradle-cache-username`<br/>`gradle-cache-password`                                                                   | build           |
| MATS - EVM Functional Tests                            | [871: [CALL] EVM Functional Tests](/.github/workflows/871-call-evm-functional-tests.yaml)        | `ref: <commit-sha>`<br/>`solo-version`, `mirror-node-version`, `json-rpc-relay-version`: from `.citr-env`               | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |
| MATS - Ethereum Spec Tests                             | [873: [CALL] Ethereum Spec Tests](/.github/workflows/873-call-ethereum-spec-tests.yaml)          | `ref: <commit-sha>`<br/>`solo-version`, `mirror-node-version`: from `.citr-env`                                         | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                | build           |

### EVM Functional Tests

#### Purpose

Runs the hardhat-based EVM functional suite of [hashgraph/hedera-evm-testing](https://github.com/hashgraph/hedera-evm-testing)
(`evm-functional-testing/`, mirroring that repository's own `evm-functional-testing.yaml` workflow) through
[871: [CALL] EVM Functional Tests](/.github/workflows/871-call-evm-functional-tests.yaml): in MATS for PRs with
smart-contract changes, so EVM and system-contract regressions block the merge, and as a panel of every XTS run, so a
regression that does get merged blocks promotion. Each shard deploys the consensus node build under test with solo
(1 consensus node, mirror node and JSON-RPC relay on kind) and runs a group of hardhat suites; the shards follow
`hedera-evm-testing`'s own `evm-functional-testing.yaml` at the pinned `evm-testing-ref`.

#### Environment

- Runs on `hl-cn-rpc-relay-lin-lg` runners (shared with the XTS JSON-RPC relay panel and the adhoc solo tests), one
  solo deployment per shard, at most 6 shards in parallel and 90 minutes per shard.
- **Part of MATS, so it gates `CI Complete`.**
  [800: [CALL] Exec MATS Tests](/.github/workflows/800-call-mats-tests.yaml) runs it next to the other MATS jobs once
  the build compiles, with per-shard check runs
  (`MATS / EVM Functional Tests / Standard (<shard>)`); a failed shard fails MATS and therefore `CI Complete`. To keep
  its solo deployments (one per shard) on the shared runner pool to the changes it covers, PR checks enable it only
  for the changes below. MATS on pushes to `main` (300) does not run it, and the MATS dry run (000) runs it only when
  `enable-evm-functional-tests` is ticked.
- **Blocking in XTS.** A failed shard fails [815: [CALL] Exec XTS Tests](/.github/workflows/815-call-xts-tests.yaml),
  so the candidate is not tagged `xts-pass` and is not promoted. XTS runs it on every candidate; the file and label
  gate below applies to PR checks only.
- In PR checks it runs only for PRs into the default branch (`main`): `hedera-evm-testing` follows the consensus node's
  `main`, so on a release branch it would eventually fail for reasons unrelated to the backport. For those PRs it
  runs only when a non-documentation file under `hedera-node/hedera-smart-contract-service/` or
  `hedera-node/hedera-smart-contract-service-impl/` changed, when the PR carries the `Run EVM Tests` or `Run Full CI`
  label, or when the PR has 0 or 100+ changed files, which the classifier treats as full CI (see
  [classify-changed-files.js](/.github/workflows/support/scripts/classify-changed-files.js)); 600 passes the result
  to 800 as `enable-evm-functional-tests`. Changes elsewhere that affect EVM behaviour, for example `ContractsConfig`
  in `hedera-node/hedera-config`, the HTS system-contract handlers in `hedera-node/hedera-token-service-impl`,
  `hedera-node/configuration/` or `hapi/`, rely on the label. The `Run EVM Tests` label must exist in the repository
  settings; 600 already re-runs on `labeled` events.
- Versions: solo, the mirror node and the JSON-RPC relay come from
  [.citr-env](/.github/workflows/support/citr/.citr-env) (`citr-solo-version`, `citr-mirror-node-version`,
  `json-rpc-relay-version`) through [855: [CALL] Extract CITR Vars](/.github/workflows/855-call-extract-citr-vars.yaml).
  On PRs, MATS reads `.citr-env` from the PR's merge commit (800's `citr-vars-ref`), so a PR that is behind its base
  branch still runs with the base branch's current versions; XTS reads it from the candidate. The suite needs mirror node
  0.163 or later (for contract results) and relay 0.79.0-rc1 or later (`TX_TYPE_4_ENABLED`, for the HIP-1340 shards),
  so keep `.citr-env` at or above both. `json-rpc-relay-version` is the relay's git tag (`v`-prefixed, because the
  relay panel 818 checks it out); 871 strips the `v` before passing it to solo. With `--mirror-node-version`, solo
  sets every mirror node image tag, web3 included, to that version, so the web3 tag in `hedera-evm-testing`'s
  [mn-values.yaml](https://github.com/hashgraph/hedera-evm-testing/blob/main/evm-functional-testing/local/mn-values.yaml)
  has no effect.
- `hedera-evm-testing` is checked out at `evm-testing-ref`, which defaults to a pinned commit SHA for now because
  that repository has no tags yet; it will be resolved back to a release tag once that is sorted out. Upstream test
  changes take effect only when a PR here bumps that default in 871 (neither 800 nor 815 passes it); give that PR the
  `Run EVM Tests` label so MATS runs the suite against the new revision.

## XTS

### Purpose

XTS (Extended Test Suite) runs additional functional tests that go beyond the scope of MATS. It includes any functional
test that runs longer than the 30-minute limit for MATS, or simply cannot fit into the MATS time budget or
parallel runners. The balance between XTS and MATS is continuously evaluated to ensure that MATS provides as much
coverage as possible while still adhering to the time constraint, and that XTS includes tests that are valuable for
catching regressions without being unnecessarily long-running.

### Environment

- XTS runs inside self-hosted github runners every 3 hours on the **default branch** (`main`).
- XTS is expected to complete within 3 hours of the test suite starting.
- XTS has a dry-run equivalent that can be run against any PR, tag, or branch.

### Workflows

- XTS runs in [226: [DISP] CITR XTS Controller](/.github/workflows/226-disp-citr-xts-controller.yaml), which reports
  the result to Chewie. Every three hours
  [900: [CRON] CITR Ext Test Suite](/.github/workflows/900-cron-extended-test-suite.yaml) dispatches it for the
  `xts-candidate` commit; `900` is to be deprecated when Chewie owns workflow dispatching.
- XTS Dry Run is triggered manually via
  the [001: [USER] CITR XTS Dry Run](/.github/workflows/001-user-dry-run-extended-test-suite.yaml) workflow.

### Included Tests

|                 Test Name                 |                                             Workflow                                             |                                                                                                                                                     Required Parameters                                                                                                                                                     |                                                                                                                Required Workflow Secrets                                                                                                                 |           Precursor Steps            |
|-------------------------------------------|--------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------|
| XTS Compile and Spotless Check            | [802: [CALL] Compile And Spotless](/.github/workflows/802-call-compile-and-spotless-check.yaml)  |                                                                                                                                                                                                                                                                                                                             | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   |                                      |
| XTS HAPI Tests (Block Node Communication) | [805: [CALL] Exec HAPI Tests](/.github/workflows/805-call-execute-hapi-tests.yaml)               | `enable-hapi-tests-bn-communication: true`<br/>`enable-network-log-capture: true`<br/>`ref: <commit-sha>`                                                                                                                                                                                                                   | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |
| XTS Timing Sensitive Tests                | [806: [CALL] Exec Timing Tests](/.github/workflows/806-call-execute-timing-sensitive-tests.yaml) | `ref: <commit-sha>`                                                                                                                                                                                                                                                                                                         | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |
| XTS Hammer Tests                          | [807: [CALL] Exec Hammer Tests](/.github/workflows/807-call-execute-hammer-tests.yaml)           | `ref: <commit-sha>`                                                                                                                                                                                                                                                                                                         | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |
| XTS Otter Tests                           | [808: [CALL] Exec Otter Tests](/.github/workflows/808-call-execute-otter-tests.yaml)             | `enable-full-otter-tests: true`<br/>`enable-network-log-capture: true`<br/>`ref: <commit-sha>`                                                                                                                                                                                                                              | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |
| JRS Panel                                 | [817: [CALL] JRS Regression](/.github/workflows/817-call-jrs-regression.yaml)                    | `panel-config: configs/suites/GCP-PRCheck-Abbrev-4N.json`<br/>`ref: <commit-sha>`<br/>`branch-name: <github.head_ref or github.ref_name>`<br/>`base-branch-name: github.base_ref or ''`<br/>`slack-results-channel: regression-test`<br/>`slack-summary-channel: regression-test`<br/>`use-branch-for-slack-channel: false` | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`<br/>`jrs-ssh-user-name`<br/>`jrs-ssh-key-file`<br/>`gcp-project-number`<br/>`gcp-sa-key-contents`<br/>`slack-api-token`<br/>`grafana-agent-username`<br/>`grafana-agent-password` | Fetch XTS Candidate<br/>Compile Code |
| Hedera Node JRS Panel                     | [817: [CALL] JRS Regression](/.github/workflows/817-call-jrs-regression.yaml)                    | `panel-config: configs/services/suites/daily/GCP-Daily-Services-Abbrev-DAB-Update-4N-2C.json`<br/>`ref: <commit-sha>`<br/>`branch-name: <github.head_ref or github.ref_name>`<br/>`hedera-tests-enabled: true`<br/>`use-branch-for-slack-channel: false`                                                                    | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`<br/>`jrs-ssh-user-name`<br/>`jrs-ssh-key-file`<br/>`gcp-project-number`<br/>`gcp-sa-key-contents`<br/>`slack-api-token`<br/>`grafana-agent-username`<br/>`grafana-agent-password` | Fetch XTS Candidate<br/>Compile Code |
| JSON-RPC Relay Regression Panel           | [818: [CALL] JSON-RPC Relay Reg](/.github/workflows/818-call-json-rpc-relay-regression.yaml)     | `ref: <commit-sha>`<br/>`solo-version: vars.CITR_SOLO_VERSION`                                                                                                                                                                                                                                                              | `access-token`<br/>`slack-detailed-report-webhook`                                                                                                                                                                                                       | Fetch XTS Candidate<br/>Compile Code |
| SDK TCK Regression Panel                  | [819: [CALL] TCK Regression](/.github/workflows/819-call-tck-regression.yaml)                    | `ref: <commit-sha>`<br/>`solo-version: vars.CITR_SOLO_VERSION`                                                                                                                                                                                                                                                              | `access-token`<br/>`slack-tck-report-webhook`<br/>`slack-detailed-report-webhook`                                                                                                                                                                        | Fetch XTS Candidate<br/>Compile Code |
| Mirror Node Regression Panel              | [820: [CALL] Mirror Node Regress](/.github/workflows/820-call-mirror-node-regression.yaml)       | `ref: <commit-sha>`<br/>`solo-version: vars.CITR_SOLO_VERSION`<br/>`helm-release-name: mirror or mirror-1`                                                                                                                                                                                                                  | `access-token`<br/>`slack-detailed-report-webhook`                                                                                                                                                                                                       | Fetch XTS Candidate<br/>Compile Code |
| Block Node Regression Panel               | [821: [CALL] Block Node Regression](/.github/workflows/821-call-block-node-regression.yaml)      | `ref: <commit-sha>`<br/>`solo-version: vars.CITR_SOLO_VERSION`                                                                                                                                                                                                                                                              | `access-token`<br/>`slack-detailed-report-webhook`                                                                                                                                                                                                       | Fetch XTS Candidate<br/>Compile Code |
| Solo 3-Stage Block Stream Cutover Panel   | [826: [CALL] Solo 3-Stage Cutover](/.github/workflows/826-call-solo-three-stage-cutover.yaml)    | `ref: <commit-sha>`<br/>`solo-version: vars.CITR_SOLO_VERSION`                                                                                                                                                                                                                                                              |                                                                                                                                                                                                                                                          | Fetch XTS Candidate<br/>Compile Code |
| EVM Functional Tests Panel                | [871: [CALL] EVM Functional Tests](/.github/workflows/871-call-evm-functional-tests.yaml)        | `ref: <commit-sha>`<br/>`solo-version: <citr-solo-version>`<br/>`mirror-node-version: <citr-mirror-node-version>`<br/>`json-rpc-relay-version: <json-rpc-relay-version>`                                                                                                                                                    | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |
| Ethereum Spec Tests Panel                 | [873: [CALL] Ethereum Spec Tests](/.github/workflows/873-call-ethereum-spec-tests.yaml)          | `ref: <commit-sha>`<br/>`solo-version: <citr-solo-version>`                                                                                                                                                                                                                                                                 | `access-token`<br/>`gradle-cache-username`<br/>`gradle-cache-password`                                                                                                                                                                                   | Fetch XTS Candidate<br/>Compile Code |

### Ethereum Spec Tests

#### Purpose

Runs the Ethereum Execution Spec Tests from the Hedera fork of the suite
([hiero-ledger/hiero-ethereum-execution-spec-tests](https://github.com/hiero-ledger/hiero-ethereum-execution-spec-tests))
through [873: [CALL] Ethereum Spec Tests](/.github/workflows/873-call-ethereum-spec-tests.yaml): in MATS for PRs with
smart-contract changes, so a regression against Ethereum behaviour blocks the merge, and as a panel of every XTS run, so
a regression that does get merged blocks promotion. The suite is split over 8 shards, each a matrix job with its own
runner and its own network (1 consensus node built from the ref under test, mirror node, JSON-RPC relay on kind),
started with `./test.sh solo start --profile spec` of
[hashgraph/hedera-evm-testing](https://github.com/hashgraph/hedera-evm-testing). On every shard each fork directory of
the suite (`tests/<fork>/`) runs in parallel against that shard's network in `execute remote` mode through the relay,
keeping only the shard's share of the tests: the pytest plugin
[spec_tests_shard.py](/.github/workflows/support/scripts/spec_tests_shard.py) sorts the collected tests by ID and deals
them out round-robin, so every shard gets about 1/8 of every fork and of every parametrised test. A final summary job
merges the shards into one result table
([summarize-spec-tests.py](/.github/workflows/support/scripts/summarize-spec-tests.py)), one `Ethereum Spec Tests
Results` artifact and one failure mode. Known-unsupported tests are skipped by the spec tests repository itself
(`docs/hedera/hedera_skips.toml`).

#### Environment

- Runs on 8 `hl-cn-rpc-relay-lin-lg` runners at once (shared with the JSON-RPC relay panel, the EVM functional tests
  and the adhoc solo tests) and targets about 25 minutes: ~8 minutes of network setup, ~10 minutes of tests and a
  fast teardown (the kind cluster is deleted directly), with a 40-minute limit per shard. A single network ran all
  tests in about 56 minutes; each shard keeps that run's per-fork worker counts for 1/8 of the tests. A PR that runs
  both the EVM functional tests and the spec tests takes 13 runners from the shared pool, so queueing for the pool
  adds to the wall-clock time.
- **Part of MATS, so it gates `CI Complete`.**
  [800: [CALL] Exec MATS Tests](/.github/workflows/800-call-mats-tests.yaml) runs it next to the other MATS jobs once
  the build compiles (`MATS / Ethereum Spec Tests / Standard`); a failed fork fails MATS and therefore `CI Complete`.
  PR checks (600) enable it for the same PRs as the [EVM Functional Tests](#evm-functional-tests) (PRs into `main`
  with a non-documentation change under the smart-contract service modules, the `Run EVM Tests` or `Run Full CI`
  label, or 0 or 100+ changed files), and also when the PR carries the `Run Ethereum Spec Tests` label, which does not
  run the EVM functional tests. The classifier passes the result to 800 as `enable-ethereum-spec-tests`. MATS on
  pushes to `main` (300) does not run it, and the MATS dry run (000) runs it only when `enable-ethereum-spec-tests` is
  ticked.
- **Blocking in XTS.** A failed fork fails [815: [CALL] Exec XTS Tests](/.github/workflows/815-call-xts-tests.yaml), so
  the candidate is not tagged `xts-pass` and is not promoted. XTS runs it on every candidate.
- Versions: solo and the mirror node come from [.citr-env](/.github/workflows/support/citr/.citr-env)
  (`citr-solo-version`, `citr-mirror-node-version`); on PRs, MATS reads `.citr-env` from the PR's merge commit (800's
  `citr-vars-ref`), XTS from the candidate. The JSON-RPC relay version is pinned by `test.sh` of `hedera-evm-testing`,
  not by `.citr-env`.
- Both test repositories are checked out at commit SHAs pinned in 873's `DEFAULT_SPEC_TESTS_REF` and
  `DEFAULT_EVM_TESTING_REF`, because neither has tags yet. Upstream test changes take effect only when a PR here bumps
  them; give that PR the `Run Ethereum Spec Tests` label so MATS runs the suite against the new revisions.
- [008: [USER] Ethereum Spec Tests](/.github/workflows/008-user-ethereum-spec-tests.yaml) runs the same workflow
  manually only (any ref, forks, worker scale or test selection); pull requests run it through MATS.


## SDCT 

> **Note: Stop-gap Design.** The SDCT workflow, Jenkins job contract and test driver described below are a stop-gap
> design that lets the GA workflow run unattended on perf1. The final design will come in the next CITR phase.

### Purpose

SDCT (Single Day Canonical Test) is designed to run long-established transaction loads by transaction types to measure
end-to-end latency performance. It serves as a benchmark for evaluating the performance of the network under various
transaction loads compared to previous releases. This test provides the official E2E latency numbers used to determine
if the E2E SLA is met. It runs on a large, mainnet-like environment.

### Environment

- SDCT runs on the **performance** (**perf1**) network that has a Mirror node setup, hosted on GCP and various external
  server providers (**Latitude**, **OVH**, **AWS**, etc.).
- SDCT is expected to complete around 24 hours after the workflow starts: up to 22 hours of test driver time plus the
  network reset.
- SDCT supports artifacts built from any PR, tag, or branch.

### Workflows

- SDCT is triggered by
  the [223: [DISP] CITR SDCT Controller](/.github/workflows/223-disp-sdct-controller.yaml)
  workflow
  - The workflow checks that the build artifact is in GCS (a missing artifact fails the run at once), starts the
    external `SDCT` Jenkins job with [sdct.sh](/.github/workflows/support/scripts/sdct.sh) and follows it until
    completion with [sdct-wait.sh](/.github/workflows/support/scripts/sdct-wait.sh)
  - A full run lasts about a day, longer than the 6 h runner job limit. `canonical-test` ends as soon as the Jenkins
    build has started; the build is then followed by a chain of jobs of at most 330 minutes each (`follow-1` …
    `follow-6` through [834: [CALL] CITR SDCT Follow](/.github/workflows/834-call-sdct-follow.yaml)), and the
    `SDCT Verdict` job decides the result
  - The workflow selects one of the SDCT tests: `sdct` (the full test, default), `mini` (the same flow in about two
    hours, for debugging and verification) or `custom` (an ad hoc test); each test is a profile of the test driver
    maintained with the Jenkins job
  - Result tags are disabled for every test, the full `sdct` test included: the `Tag SDCT Result` job only logs the
    `sdct-pass-<build>` / `sdct-fail-<build>` tag and the `git tag` / `git push` commands it would run. Failures of the
    full `sdct` test raise a Rootly
    alert (`CITR SDCT` for test failures, `CI/CD Workflows` for infrastructure and setup failures); the optional
    `skip-rootly` input (default `false`) suppresses the alert for any run. `mini` and `custom`
    results are reported in the workflow summary and artifact only
  - Slack reporting to the performance-test-reports channel is handled by the Jenkins job
  - The full `sdct` test reports its status to Chewie: `running` once the Jenkins build has started, then the final
    disposition (see [Chewie Reporting](#chewie-reporting))

### Jenkins SDCT Job Contract

The workflow relies on the following from the `SDCT` Jenkins job and its test driver.

| #  | Requirement                                                                                                                         |
|----|-------------------------------------------------------------------------------------------------------------------------------------|
| J1 | Accept the build parameters `BUILD_TAG`, `BUILD_COMMIT`, `VERSION_SERVICE`, `VERSION_BLOCKNODE`, `VERSION_MIRRORNODE` (optional: not posted when empty, so the job default applies), `GH_RUN_ID`, `GH_RUN_URL` |
|    | `BUILD_COMMIT` is the build artifact name used to reset the network; the `VERSION_*` parameters are used for reporting only |
|    | `BUILD_TAG` is the `build-tag` input on `main` and the `ref` input otherwise (e.g. `ref=v0.77.4`, `build-tag=build-v0.77.4` → `BUILD_TAG=v0.77.4`, `BUILD_COMMIT=build-v0.77.4`) |
|    | Accept `SDCT_TEST` (`sdct`, `mini`, `custom`) to select the test, defaulting to `sdct`                                        |
| J2 | Print the console markers below, with a heartbeat at least every 15 minutes                                                         |
|    | Every stage, including the network reset before the driver starts, prints at least one line every 60 minutes (the reset wait prints every 5 minutes) |
| J3 | On a fail-fast decision, stop the load, set `currentBuild.result = 'FAILURE'` and finish the build                                  |
| J4 | Always archive `sdct-result.json` (schema below) in a `post { always { ... } }` block                                               |
| J5 | Provide a service account token with Job/Read, Job/Build and Job/Cancel on `nightly/sdct`                                           |

Console markers (one per line):

```text
SDCT-STATUS: RUNNING phase=<setup|test|teardown> test=<i>/<n> name=<name> tps=<tps>
SDCT-HEARTBEAT: <iso-timestamp>
SDCT-STATUS: FAIL reason=<text>
SDCT-STATUS: PASS
```

`SDCT-STATUS: FAIL` is printed as soon as the driver decides to abort; `SDCT-STATUS: PASS` or `FAIL` is printed once at
the end of the run.

`sdct-result.json`:

```json
{
  "result": "PASS|FAIL|ERROR",
  "reason": "text, empty on PASS",
  "note": "optional text",
  "scaled": { "factor": 0.9, "original": { "max_time_test_s": 72000, "max_time_setup_s": 21600, "end_grace_s": 900 },
              "scaled": { "max_time_test_s": 64800, "max_time_setup_s": 19440, "end_grace_s": 810 } },
  "tests": [
    { "name": "Crypto Transfer", "tps": 10000, "p50_ms": 0, "p99_ms": 0, "sla_met": true, "result": "PASS|FAIL" }
  ],
  "started": "<iso-timestamp>",
  "finished": "<iso-timestamp>"
}
```

- `FAIL` is a test failure; `ERROR` is an infrastructure or setup failure (e.g. unclean environment, failed deployment).
- `p50_ms`, `p99_ms` and `sla_met` are `null` until latency collection is available.
- `note` (optional) is set when `MAX_TIME_HARD` stopped a healthy NLG in the second half of the load phase; the result
  is still `PASS`.
- `scaled` (optional) is set when the NLG pod became Ready after `POD_READY_TIMEOUT` and the driver shortened
  `MAX_TIME_TEST`, `MAX_TIME_SETUP` and `END_GRACE` by `factor` to fit `MAX_TIME_HARD`.

Workflow behavior:

- **Queue**: the queue item returned by `buildWithParameters` is polled every minute; the run fails as an
  infrastructure error if the build has not started after 10 minutes or the queue item is cancelled. Only one SDCT
  build runs at a time, so the queue is empty in practice.
- **Build**: every 5 minutes the workflow reads the build status and the new console output (`progressiveText`), and
  echoes the `SDCT-*` markers. The first poll verifies that the build's `GH_RUN_ID` matches the workflow run.
- **Fail-fast**: after a `SDCT-STATUS: FAIL` marker the workflow waits at most 30 minutes for the build to finish,
  then reports a failure.
- **Hang, errors**: no new console output for 60 minutes or 6 consecutive failed polls end the run as an
  infrastructure error; hung builds are stopped. The workflow has no overall deadline: the test driver bounds the
  SDCT run time.
- **Handoff**: `canonical-test` hands the build to `follow-1` as soon as it has started. Each follow job follows the
  build for at most 330 minutes, then hands it to the next job with the console offset and the fail-fast and hang
  timers, so markers are not replayed and the timers run on. Six follow jobs cover about 33 hours; a build still
  running after `follow-6` is stopped as an infrastructure error. The `SDCT Verdict` job
  takes the result of the last job; if a job did not report (cancelled between jobs, runner lost), it stops the
  build and reports an infrastructure error.
- **Cancel**: cancelling the workflow run stops the Jenkins build, or cancels the queue item if the build has not
  started yet, in whichever job is running at the time.
- **Serialization**: SDCT runs on the single perf1 network, so runs of the workflow are serialized and the Jenkins job
  does not run concurrent builds.
- **Verdict**: Jenkins `SUCCESS` with `sdct-result.json` `PASS` (or no file) passes; `FAILURE`, `UNSTABLE`, a `FAIL`
  marker or a `FAIL` result fails; an `ERROR` result or anything else (e.g. `ABORTED`) is an infrastructure error and
  is not tagged. Once `SDCT-STATUS: PASS` is printed (and no `FAIL` marker), the run passes: a later Jenkins
  failure, hang or unreachable build (e.g. in post-test processing) is reported as a warning in the reason only.
  `sdct-result.json` and the last 5000 console lines are uploaded as the `sdct-results` artifact by the job that
  decides the verdict.
- **Shortened runs**: `POD_READY_TIMEOUT` is a soft limit. The driver keeps waiting for Ready, then scales the test
  timers by `f = min(1, remaining / (MAX_TIME_TEST + END_GRACE))`. A shortened run that reaches `MAX_TIME_HARD` with a
  healthy NLG and at least `MIN_LOAD_TEST_TIME` of load is a pass; the step summary shows the `note` and the scaled
  timers. The console markers are unchanged.

### Mock Runs

Dispatching 223 with `mock=true` runs the same workflow against the `nightly/sdct-mock` Jenkins job instead of
`nightly/sdct`. The mock job prints a synthetic network reset, ACTIVE check and test driver output (the same
`SDCT-*` markers and `sdct-result.json`) and never touches perf1.

- `mock-scenario` selects the outcome: `pass` (default), `fail`, `post-pass-failure`, `hang`, `exhaust`, `reset-fail`,
  `not-active`, `driver-error`
- The job budget is 6 minutes, with 2 minute polls, a 3 minute fail-fast grace and a 6 minute hang check; follow job
  `k` hands off at `build start + 6k` minutes, so a scenario runs through all six follow jobs in about 35 minutes
- Tags, Rootly alerts and Chewie reports are not executed: the jobs log the commands and payloads instead
- The run name starts with `[MOCK]`

### Chewie Reporting

Only the full `sdct` test reports to Chewie, with
[report-suite-status.sh](/.github/workflows/support/chewie/report-suite-status.sh), from two jobs on the
`hl-cn-chewie-lin-sm` runner (the SDCT runner may not reach Chewie):

- `Chewie Report Running`: after `canonical-test`, when the Jenkins build has started
- `Chewie Report Final`: after `SDCT Verdict` and `Chewie Report Running` (`if: always()`), so the final status is
  always posted last

Each report gets its own token from `api/v1/auth/token` (a final report can be a day after the start), masks it, and
posts to `api/v1/suites/results` without retries (Chewie appends results, a retry could record one twice). Only
`201` is a success; any other answer is a warning with the HTTP status and Chewie's error `code` and `detail`. A Chewie
failure never fails the run, the verdict, the tag or the Rootly alert. Each run records two results (`running`, then
the final disposition); `GET api/v1/suites/results?build_number=<n>&suite_type=sdct` shows them.

| Field | Value |
|---|---|
| `build_number` | `main` with a `build-NNNNN` tag only: integer, without leading zeros (`build-00401` → `401`) |
| `branch`, `commit` | any other ref (branch `block-stream-tss`, release tag `v0.78.00-rc.13`, release branch `release/0.79`), or `main` without a `build-NNNNN` tag: `branch` is the `ref` input as typed, `commit` its 40-character head commit (a tag's commit for a tag); no `build_number`. An empty or invalid `branch` or `commit` is logged and left out, the report goes on with the other; with neither it is skipped with a warning |
| `suite_type` | `"sdct"` |
| `disposition` | see below |
| `start_time` | Jenkins build start, RFC3339 UTC, the same in both reports; the decision time if the build never started |
| `end_time` | `null` while `running`; the decision time in the final report, never before `start_time` (set to `start_time` on clock skew) |
| `workflow_run_id`, `run_attempt` | the 223 run id and attempt |

| Outcome | Disposition |
|---|---|
| Jenkins build started | `running` |
| `pass` | `passed` |
| `fail` | `failed` |
| Infrastructure error, including a Jenkins build that never started | `not_run` (TODO: refine, e.g. `isolated_issue`, once the Chewie semantics are confirmed) |
| Workflow run cancelled | `cancelled` |

### Test Breakdowns

The test is based primarily on **NLG** (network-load-generator)’s LongevityLoadTest, and its main coverage includes:

| Test Type(running in parallel) | TPS |
| --- | --- |
| Crypto | ~5K |
| HCS | ~2K |
| NFT | ~3K |
| Smartcontract | ~50 |
| Heliswap | ~300 |
| Best coverage of All Hedera Major Tx Types | < 100 TPS |
| Re-connects | At most 2 nodes in re-connect at the same time |


## SDPT

### Purpose

SDPT (Single Day Performance Test) is designed to run unthrottled high TPS tests with large states to evaluate the
throughput capability of the network at scale. It runs on a small, heterogeneous network environment to quickly identify
potential performance regressions.

### Environment

- SDPT runs inside self-hosted github runners every 24 hours on the **default branch** (`main`).
- SDPT is expected to complete within 20 hours of the test suite starting.
- SDPT has a dry-run equivalent that can be run against any PR, tag, or branch.

### Workflows

- SDPT is triggered by
  the [221: [DISP] CITR SDPT Controller](/.github/workflows/221-disp-sdpt-controller.yaml)
  workflow.
- SDPT Dry Run is triggered manually via
  the [201: [USER] CITR SDPT Ctrl Adhoc](/.github/workflows/201-user-sdpt-controller-adhoc.yaml)
  workflow.

### Hardware

The environment is allocated by Chewie. The requested shape is defined in
[sdpt-config.json](/.github/workflows/support/chewie/sdpt-config.json) and is read by
[861: [CALL] Get Test Config](/.github/workflows/861-call-get-test-config.yaml).

| Instance Group |            Role             | Quantity | CPU | Memory (MB) |
|----------------|-----------------------------|----------|-----|-------------|
| `cn-nodes`     | Consensus Nodes, CryptoBench| 9        | 39  | 256000      |
| `aux-nodes`    | Aux services and NLG client | 1        | 39  | 256000      |

The allocation duration and the time SDPT will wait for capacity come from
[`.github/chewie.yaml`](/.github/chewie.yaml). Chewie deletes the namespace when the allocation expires; the workflow
does not tear it down. See [Chewie Resource Allocation](chewie.md).

### Included Tests

|       Test Name        |                                          Workflow                                          |                Required Parameters                | Run time  |                  Precursor Steps                   |
|------------------------|--------------------------------------------------------------------------------------------|---------------------------------------------------|-----------|----------------------------------------------------|
| NftTransferLoadTest    | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | nlg-accounts,nlg-time                             | 6 hours   | Code Compiles, Solo deployed CNs/NLG onto Latitude |
| CryptoBench            | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | maxKey, numRecords, keySize, recordSize, numFiles | 4-5 hours | Code Compiles, Solo deployed CNs/NLG onto Latitude |
| HCSLoadTest            | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | nlg-accounts,nlg-time                             | 2 hours   | NftTransferLoadTest                                |
| CryptoTransferLoadTest | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | nlg-accounts,nlg-time                             | 2 hours   | HCSLoadTest                                        |
| HeliSwapLoadTest       | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | nlg-accounts                                      | 6 hours   | CryptoTransferLoadTest                             |
| SmartContractLoadTest  | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) | nlg-accounts,nlg-time                             | 2 hours   | HeliSwapLoadTest                                   |
| State Validator        | [831: [CALL] CITR Exec SDPT](/.github/workflows/831-call-single-day-performance-test.yaml) |                                                   | 30 mins   | All previous tests passed                          |

### Runtime durations, practical settings

- 1 hour with arguments: nlg-time=3 (mins), nlg-accounts=100000, files=60
- 10 hours : nlg-time=180 (mins), nlg-accounts=100000000, files=600
- 20 hours: nlg-time=330, nlg-accounts=100000000, files=6000

## SDLT

### Purpose

SDLT (Single Day Longevity Test) is designed to run a production throttled mixed TPS load on small, heterogeneous
environment to quickly identify regressions in overall network stability and robustness under load.

### Environment

- SDLT runs inside of self-hosted github runners every 24 hours on the **default branch** (`main`).
- SDLT is expected to complete within 16 hours of the test suite starting.
- SDLT has a dry-run equivalent that can be run against any PR, tag, or branch.

### Workflows

- SDLT is triggered by
  the [222: [DISP] CITR SDLT Controller](/.github/workflows/222-disp-sdlt-controller.yaml)
  workflow.
- SDLT Dry Run is triggered manually via
  the [202: [USER] CITR SDLT Ctrl Adhoc](/.github/workflows/202-user-sdlt-controller-adhoc.yaml)
  workflow.

### Hardware

The environment is allocated by Chewie. The requested shape is defined in
[sdlt-config.json](/.github/workflows/support/chewie/sdlt-config.json) and is read by
[861: [CALL] Get Test Config](/.github/workflows/861-call-get-test-config.yaml).

| Instance Group |            Role             | Quantity | CPU | Memory (MB) |
|----------------|-----------------------------|----------|-----|-------------|
| `cn-nodes`     | Consensus Nodes             | 8        | 39  | 256000      |
| `aux-nodes`    | Aux services and NLG client | 1        | 39  | 256000      |

The allocation duration and the time SDLT will wait for capacity come from
[`.github/chewie.yaml`](/.github/chewie.yaml). Chewie deletes the namespace when the allocation expires; the workflow
does not tear it down. See [Chewie Resource Allocation](chewie.md).

### Included Tests

|     Test Name     |                                         Workflow                                         |  Required Parameters  | Run time |                  Precursor Steps                   |
|-------------------|------------------------------------------------------------------------------------------|-----------------------|----------|----------------------------------------------------|
| LongevityLoadTest | [833: [CALL] CITR Exec SDLT](/.github/workflows/833-call-single-day-longevity-test.yaml) | nlg-accounts,nlg-time | 16 hours | Code Compiles, Solo deployed CNs/NLG onto Latitude |
| State Validator   | [833: [CALL] CITR Exec SDLT](/.github/workflows/833-call-single-day-longevity-test.yaml) |                       | 30 mins  | LongevityLoadTest                                  |

### LongevityLoadTest consists of the following tests, running in parallel with pre-defined throttling:

- NftTransferLoadTest, TPS=3000
- HCSLoadTest, TPS=2000
- CryptoTransferLoadTest, TPS=5000
- HeliSwapLoadTest, TPS=300
- SmartContractLoadTest, TPS=50

### Runtime durations, practical settings

- 30 mins with arguments: nlg-time=3 (mins), nlg-accounts=100000
- 1 hour : nlg-time=21 (mins), nlg-accounts=20000000
- 3 hour: nlg-time=180, nlg-accounts=20000000
- 16 hours: nlg-time=960, nlg-accounts=100000000

## MDLT

### Purpose

MDLT (Multi Day Longevity Test) is designed to run a production throttled mixed TPS load for an extended period of
time (5 days / 7200 minutes) to identify regressions in overall network stability and robustness under load. It serves
as a longer running version of SDLT to catch potential issues that may not surface within the shorter SDLT.

### Environment

- MDLT runs against a promoted build tag (`build-XXXXX`) that has already passed SDPT and SDLT.
- Like SDPT and SDLT, MDLT deploys three block nodes into the allocated namespace, pinned to the
  version in `block-node-version` in [.citr-env](/.github/workflows/support/citr/.citr-env) and passed
  through as the `bnref` input. The consensus nodes stream to those block nodes; there is no longer a
  stand-in block node hosted on the load generator pod.
- The kickoff workflow runs only a short (~3 minute) smoke on a Chewie-allocated cluster, launches the 5-day
  (7200 minute) production run in the background, and then exits so the GitHub runner is released (runners are
  capped at 6 hours).
- Chewie owns the namespace and its teardown; status is checked out-of-band via the monitor workflow.

### Workflows

Kickoff (Chewie allocates the cluster and namespace; the kickoff prints them to the job summary):

- Automated: [224: [DISP] CITR MDLT Controller](/.github/workflows/224-disp-mdlt-controller.yaml) — dispatched by Chewie
  with a `build-tag` once SDPT and SDLT have both passed for that build. Until Chewie dispatches it, the workflow also
  checks for the `sdpt-pass-`/`sdlt-pass-` tags and refuses a build without both.
- Manual: [203: [USER] CITR MDLT Ctrl Adhoc](/.github/workflows/203-user-mdlt-controller-adhoc.yaml).
- Both call the reusable
  [835: [CALL] CITR Exec MDLT](/.github/workflows/835-call-multi-day-longevity-test.yaml) executor.

Monitoring and finalization (dispatched with the Allocation ID printed by the kickoff; each resolves the
cluster + namespace from the Chewie allocation):

- [204: [DISP] CITR MDLT Monitor](/.github/workflows/204-disp-mdlt-monitor.yaml) — reports run status
  (running / passed / failed / cancelled) and block node liveness to the summary and Slack. It also
  prunes each block node's live block data (`*.blk*` older than 59 minutes) unless
  `prune-block-node-data` is unchecked — the kickoff runner exits after launching the run, so the
  runner-side cleaner loop SDPT uses cannot cover a multi-day run.
- [205: [DISP] CITR MDLT Publish Results](/.github/workflows/205-disp-mdlt-publish-results.yaml) — collects logs and
  publishes them to GCS.
- [206: [DISP] CITR MDLT Tag Result](/.github/workflows/206-disp-mdlt-tag-result.yaml) — applies the
  `mdlt-pass-XXXXX` / `mdlt-fail-XXXXX` tag based on the reported result.
- [225: [DISP] Release Chewie Allocation](/.github/workflows/225-disp-release-chewie-allocation.yaml) — releases the
  Chewie allocation early using the Allocation ID printed by the kickoff, freeing the cluster + namespace before expiry.

Namespace teardown: Chewie reclaims the namespace automatically when the allocation expires (~6 days), or a user can
release it early via `225` with the Allocation ID from the kickoff summary.

### Hardware

MDLT requests its Chewie-allocated environment from
[mdlt-config.json](/.github/workflows/support/chewie/mdlt-config.json) via
[861: [CALL] Get CITR Test Config](/.github/workflows/861-call-get-test-config.yaml).

| Instance Group |            Role             | Quantity | CPU | Memory (MB) |
|----------------|-----------------------------|----------|-----|-------------|
| `cn-nodes`     | Consensus Nodes             | 8        | 39  | 256000      |
| `aux-nodes`    | Aux services and NLG client | 1        | 39  | 256000      |

Because MDLT holds the environment for multiple days, the allocation duration must be long enough to outlive the whole
run. Two separate knobs control this, both on
[203: [USER] CITR MDLT Ctrl Adhoc](/.github/workflows/203-user-mdlt-controller-adhoc.yaml):

- `duration-minutes` — how long Chewie keeps the namespace (defaults to 6 days, giving a day of log-review headroom).
- `mdlt-length` — how long the production run itself lasts (defaults to `default_mdlt_length`, 5 days).

Workflow inputs are in minutes; the `.github/chewie.yaml` values they fall back to are in seconds, and the controller
converts. Note `default_duration` in that file is sized for a single-day run, which is why the MDLT controllers pass an
explicit `duration-minutes`. Before deploying, `835` verifies the allocated network actually has schedulable nodes and
fails fast if it does not. See [Chewie Resource Allocation](chewie.md).

### Included Tests

|     Test Name     |                                         Workflow                                         |  Required Parameters  | Run time  |                  Precursor Steps                   |
|-------------------|------------------------------------------------------------------------------------------|-----------------------|-----------|----------------------------------------------------|
| LongevityLoadTest | [835: [CALL] CITR Exec MDLT](/.github/workflows/835-call-multi-day-longevity-test.yaml)  | nlg-accounts,nlg-time | 5 days    | Code Compiles, Solo deployed BNs/CNs/NLG onto Latitude |
| Results & Logs    | [205: [DISP] CITR MDLT Publish Results](/.github/workflows/205-disp-mdlt-publish-results.yaml) | build-tag,allocation-id | after run | LongevityLoadTest                                  |

### LongevityLoadTest consists of the following tests, running in parallel with pre-defined throttling:

- NftTransferLoadTest, TPS=3000
- HCSLoadTest, TPS=2000
- CryptoTransferLoadTest, TPS=5000
- HeliSwapLoadTest, TPS=300
- SmartContractLoadTest, TPS=50

### Runtime durations, practical settings

- 30 mins with arguments: nlg-time=3 (mins), nlg-accounts=100000
- 1 hour : nlg-time=21 (mins), nlg-accounts=20000000
- 3 hour: nlg-time=180, nlg-accounts=20000000
- 5 days (MDLT production run): nlg-time=3, mdlt-length=7200, nlg-accounts=100000000

`nlg-time` sets only the initial smoke run; `mdlt-length` (minutes) sets the production run that follows it. The
kickoff (`835`) starts the smoke with `nlg-time=3`, then relaunches the same command with `-tt <mdlt-length>m` in the
background for the full run and exits. Leave `mdlt-length` blank to use `default_mdlt_length` from
[`.github/chewie.yaml`](/.github/chewie.yaml) (`432000` seconds / 5 days).

## Shortgevity

### Purpose

Shortgevity is similar to the MDLT (Multi Day Longevity Test) but runs on a mainnet-like network for a shorter period of
time. It is designed to detect stability regressions under high load in a more realistic environment.

### Environment

- Shortgevity runs on the **performance** (**perf1**) network, which is hosted on **GCP** and various external server
  hosting providers (**Latitude**, **OVH**, **AWS**, etc.).
- Shortgevity runs range from 6–8 hours to 3 days, depending on the size of the change set being tested and the
  potential impact on performance.
- Shortgevity supports artifacts built from any PR, tag, or branch.

### Workflows

- Shortgevity runs manually because it operates on an ad hoc basis and is limited by the availability of the shared
  **performance** network resource.

### Included Tests

All tests are run in parallel with adjustable total TPS. Currently runs at PROD supported 10.5K.

|                Test Type                |                     Ratio                      |
|-----------------------------------------|------------------------------------------------|
| Crypto                                  | ~30%                                           |
| HCS                                     | ~30%                                           |
| HTS                                     | ~10%                                           |
| NFT                                     | ~30%                                           |
| Smartcontract                           | ~350(including Uniswaps/ERCs)                  |
| K/V pairs                               | 200M                                           |
| Best effort coverage of Hedera Tx Types | < 100 TPS                                      |
| Re-connects                             | At most 2 nodes in re-connect at the same time |


## SDPT in HashSphere Resource Simulator, SDPT(H)

### Purpose

SDPT HashSphere (Single Day Performance Test for HashSphere) is designed to run unthrottled TPS tests with medium states to evaluate the
throughput capability of the network simulating HashSphere limitations. It runs on a small (4-nodes), heterogeneous network
environment to quickly identify potential performance regressions in HashSphere environment.

### Environment

- SDPT(H) is expected to complete within 12 hours of the test suite starting.
- SDPT(H) has a dry-run equivalent that can be run against any PR, tag, or branch.

### Workflows

- SDPT(H) Dry Run is triggered manually via
  the [207: [USER] CITR SDPT HashSphere Ctrl Adhoc](/.github/workflows/207-user-sdpt-hashsphere-controller-adhoc.yaml)
  workflow.

### Hardware

The environment is allocated by Chewie. The requested shape is defined in
[sdpt-config.json](/.github/workflows/support/chewie/sdpt-config.json) and is read by
[861: [CALL] Get Test Config](/.github/workflows/861-call-get-test-config.yaml).

SDPT(H) allows to evaluate TPSes with varioud memory/CPU limitation, given as a choice list at start.
Default ones are:
| Instance Group |            Role             | Quantity | CPU | Memory (MB) |
|----------------|-----------------------------|----------|-----|-------------|
| `cn-nodes`     | Consensus Nodes, CryptoBench| 4        | 8   | 32000       |


The allocation duration and the time SDPT(H) will wait for capacity come from
[`.github/chewie.yaml`](/.github/chewie.yaml). Chewie deletes the namespace when the allocation expires; the workflow
does not tear it down. See [Chewie Resource Allocation](chewie.md).

### Included Tests

|       Test Name        |                                          Workflow                                                                |                Required Parameters                | Run time  |                  Precursor Steps                   |
|------------------------|------------------------------------------------------------------------------------------------------------------|---------------------------------------------------|-----------|----------------------------------------------------|
| NftTransferLoadTest    | [875: [CALL] CITR Exec SDPT HashSphere](/.github/workflows/875-call-single-day-performance-hashsphere-test.yaml) | nlg-accounts,nlg-time                             | 2 hours   | Code Compiles, Solo deployed CNs/NLG onto Latitude |
| HCSLoadTest            | [875: [CALL] CITR Exec SDPT HashSphere](/.github/workflows/875-call-single-day-performance-hashsphere-test.yaml) | nlg-accounts,nlg-time                             | 40 mins   | NftTransferLoadTest                                |
| CryptoTransferLoadTest | [875: [CALL] CITR Exec SDPT HashSphere](/.github/workflows/875-call-single-day-performance-hashsphere-test.yaml) | nlg-accounts,nlg-time                             | 40 mins   | HCSLoadTest                                        |
| HeliSwapLoadTest       | [875: [CALL] CITR Exec SDPT HashSphere](/.github/workflows/875-call-single-day-performance-hashsphere-test.yaml) | nlg-accounts                                      | 2 hours   | CryptoTransferLoadTest                             |
| SmartContractLoadTest  | [875: [CALL] CITR Exec SDPT HashSphere](/.github/workflows/875-call-single-day-performance-hashsphere-test.yaml) | nlg-accounts,nlg-time                             | 40 mins   | HeliSwapLoadTest                                   |

### Runtime durations, practical settings

- 1 hour with arguments: nlg-time=3 (mins), nlg-accounts=100000
- 10 hours : nlg-time=180 (mins), nlg-accounts=100000000, files=600
