#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests .github/workflows/support/scripts/spec-tests-timeout-only-failures.py against pytest JUnit reports: a fork is
# retryable only when its report has failed tests and every one failed because a transaction was not included in a
# block in time.
set -eo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLASSIFIER="$(cd "${SCRIPT_DIR}/../scripts" && pwd)/spec-tests-timeout-only-failures.py"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT

FAILURES=0

# expect <case> <expected exit status> <expected stdout> <classifier args...>
expect() {
  local name="${1}" want_status="${2}" want_output="${3}" output status
  shift 3
  set +e
  output="$(python3 -I "${CLASSIFIER}" "${@}" 2>/dev/null)"
  status=$?
  set -e
  if [[ "${status}" == "${want_status}" && "${output}" == "${want_output}" ]]; then
    echo "PASS: ${name}"
  else
    echo "FAIL: ${name}"
    echo "  expected status ${want_status}, output:"
    printf '%s\n' "${want_output}" | sed 's/^/    /'
    echo "  actual status ${status}, output:"
    printf '%s\n' "${output}" | sed 's/^/    /'
    FAILURES=$((FAILURES + 1))
  fi
}

# report <file> <testcase elements>
report() {
  cat > "${WORK_DIR}/${1}" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<testsuites name="pytest tests"><testsuite name="pytest" errors="0" failures="0" skipped="0" tests="3" time="60.0">
<testcase classname="tests.byzantium.eip196_ec_add_mul.test_ecmul" name="test_valid[fork_Prague-state_test-zero_times_zero-ecmul]" time="9.1" />
${2}
</testsuite></testsuites>
EOF
}

BATCH_TIMEOUT='Exception: Transactions 0xe4fd ({&quot;ty&quot;:&quot;0x0&quot;}) not included in a block after 15 seconds'
SINGLE_TIMEOUT='Exception: Transaction 0x61e3 ({&quot;ty&quot;:&quot;0x0&quot;}) not included in a block after 15.0 seconds'
ECMUL_ID='tests/byzantium/eip196_ec_add_mul/test_ecmul.py::test_valid[fork_Prague-state_test-inf_times_field_modulus_minus_two-ecmul]'
SSTORE_ID='tests/istanbul/eip2200_net_gas_metering/test_sstore_combinations.py::test_sstore_combinations_initial[fork_Prague-state_test-call_1_CALL-initial_0]'
CLASS_ID='tests/cancun/eip1153_tstore/test_tstorage.py::TestTransientStorage::test_tload[fork_Prague-state_test]'

report one-timeout.xml "
<testcase classname=\"tests.byzantium.eip196_ec_add_mul.test_ecmul\" name=\"test_valid[fork_Prague-state_test-inf_times_field_modulus_minus_two-ecmul]\" time=\"16.2\">
  <failure message=\"${BATCH_TIMEOUT}\">rpc.py:1298: Exception</failure>
</testcase>"
expect "one batch timeout is retryable" 0 "${ECMUL_ID}" "${WORK_DIR}/one-timeout.xml"

report timeouts.xml "
<testcase classname=\"tests.byzantium.eip196_ec_add_mul.test_ecmul\" name=\"test_valid[fork_Prague-state_test-inf_times_field_modulus_minus_two-ecmul]\" time=\"16.2\">
  <failure message=\"${BATCH_TIMEOUT}\">rpc.py:1298: Exception</failure>
</testcase>
<testcase classname=\"tests.istanbul.eip2200_net_gas_metering.test_sstore_combinations\" name=\"test_sstore_combinations_initial[fork_Prague-state_test-call_1_CALL-initial_0]\" time=\"0.1\">
  <error message=\"failed on setup with &quot;${SINGLE_TIMEOUT}&quot;\">pre_alloc.py: Exception</error>
</testcase>
<testcase classname=\"tests.cancun.eip1153_tstore.test_tstorage.TestTransientStorage\" name=\"test_tload[fork_Prague-state_test]\" time=\"16.0\">
  <failure message=\"${SINGLE_TIMEOUT}\">rpc.py:1246: Exception</failure>
</testcase>"
expect "timeouts in a failure, a setup error and a class method are retryable" 0 \
  "${ECMUL_ID}
${SSTORE_ID}
${CLASS_ID}" "${WORK_DIR}/timeouts.xml"

report mixed.xml "
<testcase classname=\"tests.byzantium.eip196_ec_add_mul.test_ecmul\" name=\"test_valid[fork_Prague-state_test-inf_times_field_modulus_minus_two-ecmul]\" time=\"16.2\">
  <failure message=\"${BATCH_TIMEOUT}\">rpc.py:1298: Exception</failure>
</testcase>
<testcase classname=\"tests.byzantium.eip198_modexp_precompile.test_modexp\" name=\"test_modexp[fork_Prague-state_test-EIP-198-case1]\" time=\"3.0\">
  <failure message=\"Storage.KeyValueMismatchError: incorrect value in address 0x1, key 0x0: want 0x1 (dec:1), got 0x0 (dec:0)\">assert</failure>
</testcase>"
expect "a timeout alongside a real failure is not retryable" 1 "" "${WORK_DIR}/mixed.xml"

report other-error.xml "
<testcase classname=\"tests.frontier.opcodes.test_dup\" name=\"test_dup[fork_Prague-state_test-DUP1]\" time=\"600.0\">
  <error message=\"failed on setup with &quot;Exception: worker funding timed out after 600 seconds&quot;\">sender.py: Exception</error>
</testcase>"
expect "an error for another reason is not retryable" 1 "" "${WORK_DIR}/other-error.xml"

report no-failures.xml ""
expect "a report without failures is not retryable" 1 "" "${WORK_DIR}/no-failures.xml"

expect "a missing report is not retryable" 1 "" "${WORK_DIR}/does-not-exist.xml"

printf '<testsuites><testsuite' > "${WORK_DIR}/truncated.xml"
expect "a truncated report is not retryable" 1 "" "${WORK_DIR}/truncated.xml"

expect "no arguments is a usage error" 2 ""

echo
if [[ "${FAILURES}" -gt 0 ]]; then
  echo "${FAILURES} test(s) failed"
  exit 1
fi
echo "All tests passed"
