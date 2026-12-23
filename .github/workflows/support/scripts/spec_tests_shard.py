# SPDX-License-Identifier: Apache-2.0
"""pytest plugin that keeps one shard of the collected tests.

Used by 873-call-ethereum-spec-tests.yaml, which runs the Ethereum spec tests on several solo networks at once, one
per matrix job. Loaded with `-p spec_tests_shard` (this folder on PYTHONPATH) and configured through:

    SPEC_TESTS_SHARD_INDEX  0-based index of this shard
    SPEC_TESTS_SHARD_TOTAL  number of shards

The collected tests are sorted by node ID and dealt out round-robin, so the parametrised cases of one slow test are
spread over every shard and the shards stay balanced without timing data. The order is deterministic, so every
pytest-xdist worker of a shard keeps the same tests. Without the variables, or with a total of 1, nothing is removed.
"""

import os

import pytest


def _shard():
    total = int(os.environ.get("SPEC_TESTS_SHARD_TOTAL", "1") or "1")
    index = int(os.environ.get("SPEC_TESTS_SHARD_INDEX", "0") or "0")
    if total < 1 or not 0 <= index < total:
        raise pytest.UsageError(f"Invalid spec tests shard {index} of {total}")
    return index, total


@pytest.hookimpl(trylast=True)
def pytest_collection_modifyitems(config, items):
    index, total = _shard()
    if total == 1:
        return
    position = {item.nodeid: n for n, item in enumerate(sorted(items, key=lambda item: item.nodeid))}
    kept, deselected = [], []
    for item in items:
        (kept if position[item.nodeid] % total == index else deselected).append(item)
    if deselected:
        config.hook.pytest_deselected(items=deselected)
    items[:] = kept


def pytest_report_header(config):
    index, total = _shard()
    return f"spec tests shard: {index + 1} of {total}"
