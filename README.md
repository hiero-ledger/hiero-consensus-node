[![MATS](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/300-flow-build-application.yaml/badge.svg)](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/300-flow-build-application.yaml)
[![XTS](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/900-cron-extended-test-suite.yaml/badge.svg)](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/900-cron-extended-test-suite.yaml)
[![Build Candidate Promotion](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/901-cron-promote-build-candidate.yaml/badge.svg)](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/901-cron-promote-build-candidate.yaml)
[![Single Day Performance Tests](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/221-disp-sdpt-controller.yaml/badge.svg)](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/221-disp-sdpt-controller.yaml)
[![Single Day Longevity Tests](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/222-disp-sdlt-controller.yaml/badge.svg)](https://github.com/hiero-ledger/hiero-consensus-node/actions/workflows/222-disp-sdlt-controller.yaml)

[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/hiero-ledger/hiero-consensus-node/badge)](https://scorecard.dev/viewer/?uri=github.com/hiero-ledger/hiero-consensus-node)
[![CII Best Practices](https://bestpractices.coreinfrastructure.org/projects/10697/badge)](https://bestpractices.coreinfrastructure.org/projects/10697)
[![codecov](https://codecov.io/gh/hiero-ledger/hiero-consensus-node/graph/badge.svg?token=ZPMV8C93DV)](https://codecov.io/gh/hiero-ledger/hiero-consensus-node)
[![Latest Version](https://img.shields.io/github/v/tag/hiero-ledger/hiero-consensus-node?sort=semver&label=version)](README.md)
[![Made With](https://img.shields.io/badge/made_with-java-blue)](https://github.com/hiero-ledger/hiero-consensus-node/)
[![Development Branch](https://img.shields.io/badge/docs-quickstart-green.svg)](docs/gradle-quickstart.md)
[![License](https://img.shields.io/badge/license-apache2-blue.svg)](LICENSE)

# Hedera Services

Implementation of the Platform and the
[services offered](https://github.com/hashgraph/hedera-protobufs) by nodes in the
[Hedera public network](https://hedera.com).

## Overview of child modules

- _platform-sdk/_ - the basic Platform – [documentation](platform-sdk/docs/platformWiki.md)
- _hedera-node/_ - implementation of Hedera services on the Platform –
  [documentation](hedera-node/docs/)

## Getting Started

Refer to the [Hedera Architecture and Design](hedera-node/docs/design/design.md) for an architectural overview of the
Hedera Services project.

Refer to the [Quickstart Guide](docs/README.md) for how to work with this project.

## Solidity

Hedera Contracts support `pragma solidity <=0.8.9`.

## Support

If you have a question on how to use the product, please see our
[support guide](https://github.com/hashgraph/.github/blob/main/SUPPORT.md).

## Contributing

Contributions are welcome. Please see the
[contributing guide](https://github.com/hashgraph/.github/blob/main/CONTRIBUTING.md) to see how you
can get involved.

Run `./factory scan` to triage open pull requests, `./factory diagnose <number>` to inspect a
single PR or `./factory run --dry-run` to preview autonomous processing. The
[factory guide](tools/factory/README.md) covers isolated repairs, automatic test selection,
HAPI and Otter diagnostics, [Claude repairs and agent review](tools/factory/README.md#ai-repairs-and-agent-review),
[Claude in GitHub Actions](tools/factory/README.md#run-claude-in-github-actions),
[automatic retries](tools/factory/README.md#automatic-repair-retries),
[human approval and publication previews](tools/factory/README.md#human-approval-and-publication-previews),
[publishing and CI monitoring](tools/factory/README.md#publishing-an-approved-commit),
[automatic repair after CI failures](tools/factory/README.md#automatic-repair-after-ci-failures), and
[merge readiness and human confirmation](tools/factory/README.md#merge-readiness-and-human-confirmation).

## Code of Conduct

This project is governed by the
[Contributor Covenant Code of Conduct](https://github.com/hashgraph/.github/blob/main/CODE_OF_CONDUCT.md).
By participating, you are expected to uphold this code of conduct.

## License

[Apache License 2.0](LICENSE)
