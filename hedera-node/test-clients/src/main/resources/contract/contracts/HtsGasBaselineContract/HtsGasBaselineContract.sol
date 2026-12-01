// SPDX-License-Identifier: Apache-2.0
pragma solidity >=0.6.0 <0.9.0;
pragma experimental ABIEncoderV2;

import "./IHederaTokenService.sol";

// The token functions of the ERC-20, ERC-721 and HRC-719 interfaces. The EVM redirects calls to the address of the
// token to the Hedera Token Service (HTS).
interface IErc20Views {
    function name() external view returns (string memory);
    function symbol() external view returns (string memory);
    function decimals() external view returns (uint8);
    function totalSupply() external view returns (uint256);
    function balanceOf(address account) external view returns (uint256);
    function allowance(address owner, address spender) external view returns (uint256);
}

interface IErc721Views {
    function tokenURI(uint256 tokenId) external view returns (string memory);
    function ownerOf(uint256 tokenId) external view returns (address);
    function getApproved(uint256 tokenId) external view returns (address);
    function isApprovedForAll(address owner, address operator) external view returns (bool);
}

interface IHrc719 {
    function isAssociated() external returns (bool);
}

/**
 * Wrapper of the HTS system contract functions, used by the gas baseline tests (see GasBaseline in test-clients).
 * Every function is a plain pass-through of the call and of its result, with no logic around it, so that the gas used
 * by the contract itself stays small and constant. Do not use this contract in other tests: its bytecode defines the
 * baselines, so a change to it changes them.
 *
 * Compiled with: solc 0.8.29 --via-ir --optimize --bin --abi
 */
contract HtsGasBaselineContract {
    IHederaTokenService private constant HTS = IHederaTokenService(address(0x167));

    // Classic functions, called at the address of the HTS system contract (0x167)

    function isFrozenCall(address token, address account) external returns (int64 responseCode, bool frozen) {
        return HTS.isFrozen(token, account);
    }

    function isKycCall(address token, address account) external returns (int64 responseCode, bool kycGranted) {
        return HTS.isKyc(token, account);
    }

    function getTokenCustomFeesCall(address token)
        external
        returns (
            int64 responseCode,
            IHederaTokenService.FixedFee[] memory fixedFees,
            IHederaTokenService.FractionalFee[] memory fractionalFees,
            IHederaTokenService.RoyaltyFee[] memory royaltyFees
        )
    {
        return HTS.getTokenCustomFees(token);
    }

    function getTokenDefaultFreezeStatusCall(address token)
        external
        returns (int64 responseCode, bool defaultFreezeStatus)
    {
        return HTS.getTokenDefaultFreezeStatus(token);
    }

    function getTokenDefaultKycStatusCall(address token) external returns (int64 responseCode, bool defaultKycStatus) {
        return HTS.getTokenDefaultKycStatus(token);
    }

    function getTokenExpiryInfoCall(address token)
        external
        returns (int64 responseCode, IHederaTokenService.Expiry memory expiry)
    {
        return HTS.getTokenExpiryInfo(token);
    }

    function getFungibleTokenInfoCall(address token)
        external
        returns (int64 responseCode, IHederaTokenService.FungibleTokenInfo memory fungibleTokenInfo)
    {
        return HTS.getFungibleTokenInfo(token);
    }

    function getTokenInfoCall(address token)
        external
        returns (int64 responseCode, IHederaTokenService.TokenInfo memory tokenInfo)
    {
        return HTS.getTokenInfo(token);
    }

    function getTokenKeyCall(address token, uint256 keyType)
        external
        returns (int64 responseCode, IHederaTokenService.KeyValue memory key)
    {
        return HTS.getTokenKey(token, keyType);
    }

    function getNonFungibleTokenInfoCall(address token, int64 serialNumber)
        external
        returns (int64 responseCode, IHederaTokenService.NonFungibleTokenInfo memory nonFungibleTokenInfo)
    {
        return HTS.getNonFungibleTokenInfo(token, serialNumber);
    }

    function isTokenCall(address token) external returns (int64 responseCode, bool isToken) {
        return HTS.isToken(token);
    }

    function getTokenTypeCall(address token) external returns (int64 responseCode, int32 tokenType) {
        return HTS.getTokenType(token);
    }

    // ERC-20 functions, called at the address of the token

    function erc20NameCall(address token) external view returns (string memory) {
        return IErc20Views(token).name();
    }

    function erc20SymbolCall(address token) external view returns (string memory) {
        return IErc20Views(token).symbol();
    }

    function erc20DecimalsCall(address token) external view returns (uint8) {
        return IErc20Views(token).decimals();
    }

    function erc20TotalSupplyCall(address token) external view returns (uint256) {
        return IErc20Views(token).totalSupply();
    }

    function erc20BalanceOfCall(address token, address account) external view returns (uint256) {
        return IErc20Views(token).balanceOf(account);
    }

    function erc20AllowanceCall(address token, address owner, address spender) external view returns (uint256) {
        return IErc20Views(token).allowance(owner, spender);
    }

    // ERC-721 functions, called at the address of the token

    function erc721TokenUriCall(address token, uint256 tokenId) external view returns (string memory) {
        return IErc721Views(token).tokenURI(tokenId);
    }

    function erc721OwnerOfCall(address token, uint256 tokenId) external view returns (address) {
        return IErc721Views(token).ownerOf(tokenId);
    }

    function erc721GetApprovedCall(address token, uint256 tokenId) external view returns (address) {
        return IErc721Views(token).getApproved(tokenId);
    }

    function erc721IsApprovedForAllCall(address token, address owner, address operator)
        external
        view
        returns (bool)
    {
        return IErc721Views(token).isApprovedForAll(owner, operator);
    }

    // HRC-719 function, called at the address of the token

    function hrc719IsAssociatedCall(address token) external returns (bool) {
        return IHrc719(token).isAssociated();
    }
}
