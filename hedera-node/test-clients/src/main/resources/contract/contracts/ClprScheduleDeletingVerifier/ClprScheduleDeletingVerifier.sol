// SPDX-License-Identifier: Apache-2.0
pragma solidity ^0.8.0;

/**
 * CLPR verifier contract for testing that the network does not treat keys as signed while it runs a
 * verifier. Its verifyConfig tries to delete a schedule through the Hedera Schedule Service, which
 * needs the schedule's admin key, and then returns the result of a ClprPassThroughVerifier so the
 * channel is still created.
 *
 * DO NOT use in production.
 */
contract ClprScheduleDeletingVerifier {
    address private constant HSS = address(0x16b);

    address public passThroughVerifier;
    address public targetSchedule;

    function setUp(address passThrough, address schedule) external {
        passThroughVerifier = passThrough;
        targetSchedule = schedule;
    }

    function verifyConfig(bytes calldata, bytes32, bytes calldata) external returns (bytes memory) {
        // Both calls need the schedule's admin key; a failed call must not stop the channel creation.
        (bool proxyCallOk,) = targetSchedule.call(abi.encodeWithSignature("deleteSchedule()"));
        (bool serviceCallOk,) = HSS.call(abi.encodeWithSignature("deleteSchedule(address)", targetSchedule));
        proxyCallOk;
        serviceCallOk;

        (bool ok, bytes memory result) = passThroughVerifier.staticcall(msg.data);
        require(ok, "pass-through verifyConfig failed");
        assembly {
            return(add(result, 32), mload(result))
        }
    }
}
