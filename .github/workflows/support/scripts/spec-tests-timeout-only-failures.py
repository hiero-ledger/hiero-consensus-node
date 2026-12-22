#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
#
# Decides whether a fork of the Ethereum spec tests may be retried: only when its JUnit report has at least one failed
# or errored test and every one failed because a transaction was not included in a block within the test framework's
# wait (`--tx-wait-timeout`). A missing or unreadable report, or one without failures, is never retryable.
#
# Used by 873-call-ethereum-spec-tests.yaml, which reruns just those tests once.
#
# Usage: spec-tests-timeout-only-failures.py <junit.xml>
#
# Prints the pytest node ID of each failed test, one per line, e.g.
#   tests/byzantium/eip196_ec_add_mul/test_ecmul.py::test_valid[fork_Prague-state_test-...]
# Exit status: 0 retryable, 1 not retryable, 2 usage error.
import re
import sys
import xml.etree.ElementTree as ET

# Raised by execution_testing.rpc for one transaction ("Transaction 0x… (…) not included in a block after 15 seconds")
# and for a batch ("Transactions 0x… (…), 0x… (…) not included in a block after 15 seconds").
TIMEOUT = re.compile(r"not included in a block after [0-9.]+ seconds")


def node_id(case):
    """Rebuilds the node ID pytest reported from a <testcase>: `tests.fork.dir.test_file[.Class]` + name."""
    parts = case.get("classname", "").split(".")
    # The module is the last part that names a test file (python_files = test_*.py); any parts after it are classes.
    module = max((i for i, part in enumerate(parts) if part.startswith("test_")), default=len(parts) - 1)
    path = "/".join(parts[: module + 1]) + ".py"
    return "::".join([path, *parts[module + 1 :], case.get("name", "")])


def main(argv):
    if len(argv) != 2:
        print(f"Usage: {argv[0]} <junit.xml>", file=sys.stderr)
        return 2
    try:
        root = ET.parse(argv[1]).getroot()
    except (OSError, ET.ParseError) as error:
        print(f"Not retryable: no readable JUnit report ({error})", file=sys.stderr)
        return 1

    failed = []
    for case in root.iter("testcase"):
        problems = [element for element in case if element.tag in ("failure", "error")]
        if not problems:
            continue
        for element in problems:
            message = (element.get("message") or "") + "\n" + (element.text or "")
            if not TIMEOUT.search(message):
                print(f"Not retryable: {node_id(case)} failed for another reason", file=sys.stderr)
                return 1
        failed.append(node_id(case))

    if not failed:
        print("Not retryable: the report has no failed tests", file=sys.stderr)
        return 1
    print("\n".join(dict.fromkeys(failed)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
