// SPDX-License-Identifier: Apache-2.0
pragma solidity >=0.6.0 <0.9.0;
pragma experimental ABIEncoderV2;

import "../IHederaTokenService/IHederaTokenService.sol";

interface IHts16c {
    struct ExpiryV2 {
        int64 second;
        address autoRenewAccount;
        int64 autoRenewPeriod;
    }

    struct HederaTokenWithMetadata {
        string name;
        string symbol;
        address treasury;
        string memo;
        bool tokenSupplyType;
        int64 maxSupply;
        bool freezeDefault;
        IHederaTokenService.TokenKey[] tokenKeys;
        ExpiryV2 expiry;
        bytes metadata;
    }

    struct FixedFeeV2 {
        int64 amount;
        address tokenId;
        bool useHbarsForPayment;
        bool useCurrentTokenForPayment;
        address feeCollector;
    }

    struct FractionalFeeV2 {
        int64 numerator;
        int64 denominator;
        int64 minimumAmount;
        int64 maximumAmount;
        bool netOfTransfers;
        address feeCollector;
    }

    struct RoyaltyFeeV2 {
        int64 numerator;
        int64 denominator;
        int64 amount;
        address tokenId;
        bool useHbarsForPayment;
        address feeCollector;
    }

    struct TokenInfoV2 {
        HederaTokenWithMetadata token;
        int64 totalSupply;
        bool deleted;
        bool defaultKycStatus;
        bool pauseStatus;
        IHederaTokenService.FixedFee[] fixedFees;
        IHederaTokenService.FractionalFee[] fractionalFees;
        IHederaTokenService.RoyaltyFee[] royaltyFees;
        string ledgerId;
    }

    struct FungibleTokenInfoV2 {
        TokenInfoV2 tokenInfo;
        int32 decimals;
    }

    struct NonFungibleTokenInfoV2 {
        TokenInfoV2 tokenInfo;
        int64 serialNumber;
        address ownerId;
        int64 creationTime;
        bytes metadata;
        address spenderId;
    }

    function createFungibleToken(HederaTokenWithMetadata memory token, int64 initialTotalSupply, int32 decimals)
        external
        payable
        returns (int64 responseCode, address tokenAddress);

    function createFungibleTokenWithCustomFees(
        HederaTokenWithMetadata memory token,
        int64 initialTotalSupply,
        int32 decimals,
        FixedFeeV2[] memory fixedFees,
        FractionalFeeV2[] memory fractionalFees
    ) external payable returns (int64 responseCode, address tokenAddress);

    function createNonFungibleToken(HederaTokenWithMetadata memory token)
        external
        payable
        returns (int64 responseCode, address tokenAddress);

    function createNonFungibleTokenWithCustomFees(
        HederaTokenWithMetadata memory token,
        FixedFeeV2[] memory fixedFees,
        RoyaltyFeeV2[] memory royaltyFees
    ) external payable returns (int64 responseCode, address tokenAddress);

    function getTokenInfo(address token) external returns (int64 responseCode, TokenInfoV2 memory tokenInfo);

    function getFungibleTokenInfo(address token)
        external
        returns (int64 responseCode, FungibleTokenInfoV2 memory fungibleTokenInfo);

    function getNonFungibleTokenInfo(address token, int64 serialNumber)
        external
        returns (int64 responseCode, NonFungibleTokenInfoV2 memory nonFungibleTokenInfo);

    function getTokenKey(address token, uint256 keyType)
        external
        returns (int64 responseCode, IHederaTokenService.KeyValue memory key);

    function getTokenType(address token) external returns (int64 responseCode, int32 tokenType);

    function updateTokenKeys(address token, IHederaTokenService.TokenKey[] memory keys)
        external
        returns (int64 responseCode);

    function updateTokenInfo(address token, HederaTokenWithMetadata memory tokenInfo)
        external
        returns (int64 responseCode);

    function updateNFTsMetadata(address token, int64[] memory serialNumbers, bytes memory metadata)
        external
        returns (int64 responseCode);

    function isFrozen(address token, address account) external returns (int64 responseCode, bool frozen);

    function pauseToken(address token) external returns (int64 responseCode);

    function transferToken(address token, address sender, address recipient, int64 amount)
        external
        returns (int64 responseCode);
}

/**
 * Wrapper of the HTS system contract functions at 0x16c, used by the gas baseline tests (see GasBaseline in
 * test-clients). Every function is a plain pass-through of the call and of its result, with no logic around it, so
 * that the gas used by the contract itself stays small and constant. Do not use this contract in other tests: its
 * bytecode defines the baselines, so a change to it changes them.
 *
 * Compiled with: solc 0.8.29 --via-ir --optimize --bin --abi
 */
contract Hts16cGasBaselineContract {
    IHts16c private constant HTS_16C = IHts16c(address(0x16c));

    // Token creation (WITH_METADATA) at 0x16c

    function createFungibleTokenCall(
        IHts16c.HederaTokenWithMetadata memory token,
        int64 initialTotalSupply,
        int32 decimals
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS_16C.createFungibleToken{value: msg.value}(token, initialTotalSupply, decimals);
    }

    function createFungibleTokenWithCustomFeesCall(
        IHts16c.HederaTokenWithMetadata memory token,
        int64 initialTotalSupply,
        int32 decimals,
        IHts16c.FixedFeeV2[] memory fixedFees,
        IHts16c.FractionalFeeV2[] memory fractionalFees
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS_16C.createFungibleTokenWithCustomFees{value: msg.value}(
            token, initialTotalSupply, decimals, fixedFees, fractionalFees
        );
    }

    function createNonFungibleTokenCall(IHts16c.HederaTokenWithMetadata memory token)
        external
        payable
        returns (int64 responseCode, address tokenAddress)
    {
        return HTS_16C.createNonFungibleToken{value: msg.value}(token);
    }

    function createNonFungibleTokenWithCustomFeesCall(
        IHts16c.HederaTokenWithMetadata memory token,
        IHts16c.FixedFeeV2[] memory fixedFees,
        IHts16c.RoyaltyFeeV2[] memory royaltyFees
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS_16C.createNonFungibleTokenWithCustomFees{value: msg.value}(token, fixedFees, royaltyFees);
    }

    // Views at 0x16c

    function getTokenInfoCall(address token)
        external
        returns (int64 responseCode, IHts16c.TokenInfoV2 memory tokenInfo)
    {
        return HTS_16C.getTokenInfo(token);
    }

    function getFungibleTokenInfoCall(address token)
        external
        returns (int64 responseCode, IHts16c.FungibleTokenInfoV2 memory fungibleTokenInfo)
    {
        return HTS_16C.getFungibleTokenInfo(token);
    }

    function getNonFungibleTokenInfoCall(address token, int64 serialNumber)
        external
        returns (int64 responseCode, IHts16c.NonFungibleTokenInfoV2 memory nonFungibleTokenInfo)
    {
        return HTS_16C.getNonFungibleTokenInfo(token, serialNumber);
    }

    function getTokenKeyCall(address token, uint256 keyType)
        external
        returns (int64 responseCode, IHederaTokenService.KeyValue memory key)
    {
        return HTS_16C.getTokenKey(token, keyType);
    }

    function getTokenTypeCall(address token) external returns (int64 responseCode, int32 tokenType) {
        return HTS_16C.getTokenType(token);
    }

    // Updates at 0x16c

    function updateTokenKeysCall(address token, IHederaTokenService.TokenKey[] memory keys)
        external
        returns (int64 responseCode)
    {
        return HTS_16C.updateTokenKeys(token, keys);
    }

    function updateTokenInfoCall(address token, IHts16c.HederaTokenWithMetadata memory tokenInfo)
        external
        returns (int64 responseCode)
    {
        return HTS_16C.updateTokenInfo(token, tokenInfo);
    }

    function updateNFTsMetadataCall(address token, int64[] memory serialNumbers, bytes memory metadata)
        external
        returns (int64 responseCode)
    {
        return HTS_16C.updateNFTsMetadata(token, serialNumbers, metadata);
    }

    // Sample of shared functions at 0x16c (view, dispatching call, transfer)

    function isFrozenCall(address token, address account) external returns (int64 responseCode, bool frozen) {
        return HTS_16C.isFrozen(token, account);
    }

    function pauseTokenCall(address token) external returns (int64 responseCode) {
        return HTS_16C.pauseToken(token);
    }

    function transferTokenCall(address token, address sender, address recipient, int64 amount)
        external
        returns (int64 responseCode)
    {
        return HTS_16C.transferToken(token, sender, recipient, amount);
    }
}
