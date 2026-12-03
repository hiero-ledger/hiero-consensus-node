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

// The HTS system contract implements approveNFT with a uint256 serial number, unlike IHederaTokenService
interface IHtsApproveNft {
    function approveNFT(address token, address approved, uint256 serialNumber) external returns (int64 responseCode);
}

// The classic transfers with an allowance, and the cryptoTransfer with hbar, are not in IHederaTokenService (or have
// other types there), but the HTS system contract implements them
interface IHtsTransfers {
    struct AccountAmount {
        address accountID;
        int64 amount;
        bool isApproval;
    }

    struct TransferList {
        AccountAmount[] transfers;
    }

    struct NftTransfer {
        address senderAccountID;
        address receiverAccountID;
        int64 serialNumber;
        bool isApproval;
    }

    struct TokenTransferList {
        address token;
        AccountAmount[] transfers;
        NftTransfer[] nftTransfers;
    }

    function cryptoTransfer(TransferList memory transferList, TokenTransferList[] memory tokenTransfers)
        external
        returns (int64 responseCode);

    function transferFrom(address token, address from, address to, uint256 amount)
        external
        returns (int64 responseCode);

    function transferFromNFT(address token, address from, address to, uint256 serialNumber)
        external
        returns (int64 responseCode);
}

interface IErc20Transfers {
    function transfer(address to, uint256 amount) external returns (bool);
    function transferFrom(address from, address to, uint256 amount) external returns (bool);
}

interface IErc721Transfers {
    function transferFrom(address from, address to, uint256 tokenId) external;
}

interface IErc20Approvals {
    function approve(address spender, uint256 amount) external returns (bool);
}

interface IErc721Approvals {
    function approve(address to, uint256 tokenId) external;
    function setApprovalForAll(address operator, bool approved) external;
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

    // Classic functions that dispatch a transaction, called at the address of the HTS system contract (0x167)

    function mintTokenCall(address token, uint64 amount, bytes[] memory metadata)
        external
        returns (int64 responseCode, uint64 newTotalSupply, int64[] memory serialNumbers)
    {
        return HTS.mintToken(token, amount, metadata);
    }

    function burnTokenCall(address token, uint64 amount, int64[] memory serialNumbers)
        external
        returns (int64 responseCode, uint64 newTotalSupply)
    {
        return HTS.burnToken(token, amount, serialNumbers);
    }

    function associateTokenCall(address account, address token) external returns (int64 responseCode) {
        return HTS.associateToken(account, token);
    }

    function dissociateTokenCall(address account, address token) external returns (int64 responseCode) {
        return HTS.dissociateToken(account, token);
    }

    function approveCall(address token, address spender, uint256 amount) external returns (int64 responseCode) {
        return HTS.approve(token, spender, amount);
    }

    function approveNFTCall(address token, address approved, uint256 serialNumber)
        external
        returns (int64 responseCode)
    {
        return IHtsApproveNft(address(HTS)).approveNFT(token, approved, serialNumber);
    }

    function setApprovalForAllCall(address token, address operator, bool approved)
        external
        returns (int64 responseCode)
    {
        return HTS.setApprovalForAll(token, operator, approved);
    }

    // ERC-20 and ERC-721 functions that dispatch a transaction, called at the address of the token

    function erc20ApproveCall(address token, address spender, uint256 amount) external returns (bool) {
        return IErc20Approvals(token).approve(spender, amount);
    }

    function erc721ApproveCall(address token, address to, uint256 tokenId) external {
        IErc721Approvals(token).approve(to, tokenId);
    }

    function erc721SetApprovalForAllCall(address token, address operator, bool approved) external {
        IErc721Approvals(token).setApprovalForAll(operator, approved);
    }

    function freezeTokenCall(address token, address account) external returns (int64 responseCode) {
        return HTS.freezeToken(token, account);
    }

    function unfreezeTokenCall(address token, address account) external returns (int64 responseCode) {
        return HTS.unfreezeToken(token, account);
    }

    function grantTokenKycCall(address token, address account) external returns (int64 responseCode) {
        return HTS.grantTokenKyc(token, account);
    }

    function revokeTokenKycCall(address token, address account) external returns (int64 responseCode) {
        return HTS.revokeTokenKyc(token, account);
    }

    function pauseTokenCall(address token) external returns (int64 responseCode) {
        return HTS.pauseToken(token);
    }

    function unpauseTokenCall(address token) external returns (int64 responseCode) {
        return HTS.unpauseToken(token);
    }

    function wipeTokenAccountCall(address token, address account, uint32 amount) external returns (int64 responseCode) {
        return HTS.wipeTokenAccount(token, account, amount);
    }

    function wipeTokenAccountNFTCall(address token, address account, int64[] memory serialNumbers)
        external
        returns (int64 responseCode)
    {
        return HTS.wipeTokenAccountNFT(token, account, serialNumbers);
    }

    function deleteTokenCall(address token) external returns (int64 responseCode) {
        return HTS.deleteToken(token);
    }

    function updateTokenInfoCall(address token, IHederaTokenService.HederaToken memory tokenInfo)
        external
        returns (int64 responseCode)
    {
        return HTS.updateTokenInfo(token, tokenInfo);
    }

    function updateTokenExpiryInfoCall(address token, IHederaTokenService.Expiry memory expiryInfo)
        external
        returns (int64 responseCode)
    {
        return HTS.updateTokenExpiryInfo(token, expiryInfo);
    }

    function updateTokenKeysCall(address token, IHederaTokenService.TokenKey[] memory keys)
        external
        returns (int64 responseCode)
    {
        return HTS.updateTokenKeys(token, keys);
    }

    // Transfers, called at the address of the HTS system contract (0x167)

    function cryptoTransferCall(IHederaTokenService.TokenTransferList[] memory tokenTransfers)
        external
        returns (int64 responseCode)
    {
        return HTS.cryptoTransfer(tokenTransfers);
    }

    function cryptoTransferV2Call(
        IHtsTransfers.TransferList memory transferList,
        IHtsTransfers.TokenTransferList[] memory tokenTransfers
    ) external returns (int64 responseCode) {
        return IHtsTransfers(address(HTS)).cryptoTransfer(transferList, tokenTransfers);
    }

    function transferTokensCall(address token, address[] memory accountIds, int64[] memory amounts)
        external
        returns (int64 responseCode)
    {
        return HTS.transferTokens(token, accountIds, amounts);
    }

    function transferTokenCall(address token, address sender, address recipient, int64 amount)
        external
        returns (int64 responseCode)
    {
        return HTS.transferToken(token, sender, recipient, amount);
    }

    function transferNFTsCall(
        address token,
        address[] memory senders,
        address[] memory receivers,
        int64[] memory serialNumbers
    ) external returns (int64 responseCode) {
        return HTS.transferNFTs(token, senders, receivers, serialNumbers);
    }

    function transferNFTCall(address token, address sender, address recipient, int64 serialNumber)
        external
        returns (int64 responseCode)
    {
        return HTS.transferNFT(token, sender, recipient, serialNumber);
    }

    function transferFromCall(address token, address from, address to, uint256 amount)
        external
        returns (int64 responseCode)
    {
        return IHtsTransfers(address(HTS)).transferFrom(token, from, to, amount);
    }

    function transferFromNFTCall(address token, address from, address to, uint256 serialNumber)
        external
        returns (int64 responseCode)
    {
        return IHtsTransfers(address(HTS)).transferFromNFT(token, from, to, serialNumber);
    }

    // ERC-20 and ERC-721 transfers, called at the address of the token

    function erc20TransferCall(address token, address to, uint256 amount) external returns (bool) {
        return IErc20Transfers(token).transfer(to, amount);
    }

    function erc20TransferFromCall(address token, address from, address to, uint256 amount) external returns (bool) {
        return IErc20Transfers(token).transferFrom(from, to, amount);
    }

    function erc721TransferFromCall(address token, address from, address to, uint256 tokenId) external {
        IErc721Transfers(token).transferFrom(from, to, tokenId);
    }
}
