// SPDX-License-Identifier: Apache-2.0
pragma solidity >=0.6.0 <0.9.0;
pragma experimental ABIEncoderV2;

import "../IHederaTokenService/IHederaTokenService.sol";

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
    function associate() external returns (int64 responseCode);
    function dissociate() external returns (int64 responseCode);
}

// The classic allowance functions take the serial number of an NFT as a uint256, unlike IHederaTokenService, which the
// HTS system contract implements
interface IHtsAllowances {
    function getApproved(address token, uint256 serialNumber) external returns (int64 responseCode, address approved);
}

// The functions that update the custom fees of a token. Their fees have int64 fields, unlike the fees of
// IHederaTokenService
interface IHtsFeeUpdates {
    struct FixedFee {
        int64 amount;
        address tokenId;
        bool useHbarsForPayment;
        bool useCurrentTokenForPayment;
        address feeCollector;
    }

    struct FractionalFee {
        int64 numerator;
        int64 denominator;
        int64 minimumAmount;
        int64 maximumAmount;
        bool netOfTransfers;
        address feeCollector;
    }

    struct RoyaltyFee {
        int64 numerator;
        int64 denominator;
        int64 amount;
        address tokenId;
        bool useHbarsForPayment;
        address feeCollector;
    }

    function updateFungibleTokenCustomFees(address token, FixedFee[] memory fixedFees, FractionalFee[] memory fractionalFees)
        external
        returns (int64 responseCode);

    function updateNonFungibleTokenCustomFees(address token, FixedFee[] memory fixedFees, RoyaltyFee[] memory royaltyFees)
        external
        returns (int64 responseCode);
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

// Airdrops: the HTS system contract at 0x167 (airdrop, and the batch cancel, claim and reject) ...
interface IHtsAirdrops {
    struct PendingAirdrop {
        address sender;
        address receiver;
        address token;
        int64 serial;
    }

    struct NftId {
        address token;
        int64 serial;
    }

    function airdropTokens(IHtsTransfers.TokenTransferList[] memory tokenTransfers)
        external
        returns (int32 responseCode);

    function cancelAirdrops(PendingAirdrop[] memory pendingAirdrops) external returns (int64 responseCode);

    function claimAirdrops(PendingAirdrop[] memory pendingAirdrops) external returns (int64 responseCode);

    function rejectTokens(address rejectingAddress, address[] memory ftTokens, NftId[] memory nftIds)
        external
        returns (int64 responseCode);
}

// ... and the functions at the address of the token (HRC-904 and HRC-1028)
interface IHrcAirdrops {
    function cancelAirdropFT(address receiver) external returns (int64 responseCode);
    function cancelAirdropNFT(address receiver, int64 serial) external returns (int64 responseCode);
    function claimAirdropFT(address sender) external returns (int64 responseCode);
    function claimAirdropNFT(address sender, int64 serial) external returns (int64 responseCode);
    function rejectTokenFT() external returns (int64 responseCode);
    function rejectTokenNFTs(int64[] memory serials) external returns (int64 responseCode);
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

    function allowanceCall(address token, address owner, address spender)
        external
        returns (int64 responseCode, uint256 amount)
    {
        return HTS.allowance(token, owner, spender);
    }

    function getApprovedCall(address token, uint256 serialNumber)
        external
        returns (int64 responseCode, address approved)
    {
        return IHtsAllowances(address(0x167)).getApproved(token, serialNumber);
    }

    function isApprovedForAllCall(address token, address owner, address operator)
        external
        returns (int64 responseCode, bool approved)
    {
        return HTS.isApprovedForAll(token, owner, operator);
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

    function associateTokensCall(address account, address[] memory tokens) external returns (int64 responseCode) {
        return HTS.associateTokens(account, tokens);
    }

    function dissociateTokensCall(address account, address[] memory tokens) external returns (int64 responseCode) {
        return HTS.dissociateTokens(account, tokens);
    }

    function hrc719AssociateCall(address token) external returns (int64 responseCode) {
        return IHrc719(token).associate();
    }

    function hrc719DissociateCall(address token) external returns (int64 responseCode) {
        return IHrc719(token).dissociate();
    }

    function updateFungibleTokenCustomFeesCall(
        address token,
        IHtsFeeUpdates.FixedFee[] memory fixedFees,
        IHtsFeeUpdates.FractionalFee[] memory fractionalFees
    ) external returns (int64 responseCode) {
        return IHtsFeeUpdates(address(0x167)).updateFungibleTokenCustomFees(token, fixedFees, fractionalFees);
    }

    function updateNonFungibleTokenCustomFeesCall(
        address token,
        IHtsFeeUpdates.FixedFee[] memory fixedFees,
        IHtsFeeUpdates.RoyaltyFee[] memory royaltyFees
    ) external returns (int64 responseCode) {
        return IHtsFeeUpdates(address(0x167)).updateNonFungibleTokenCustomFees(token, fixedFees, royaltyFees);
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

    // Token creation, called at the address of the HTS system contract (0x167). The call is payable: the value is the
    // part of the price of the creation that is not paid as gas.

    function createFungibleTokenCall(
        IHederaTokenService.HederaToken memory token,
        uint256 initialTotalSupply,
        uint256 decimals
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS.createFungibleToken{value: msg.value}(token, initialTotalSupply, decimals);
    }

    function createFungibleTokenWithCustomFeesCall(
        IHederaTokenService.HederaToken memory token,
        uint256 initialTotalSupply,
        uint256 decimals,
        IHederaTokenService.FixedFee[] memory fixedFees,
        IHederaTokenService.FractionalFee[] memory fractionalFees
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS.createFungibleTokenWithCustomFees{value: msg.value}(
            token, initialTotalSupply, decimals, fixedFees, fractionalFees
        );
    }

    function createNonFungibleTokenCall(IHederaTokenService.HederaToken memory token)
        external
        payable
        returns (int64 responseCode, address tokenAddress)
    {
        return HTS.createNonFungibleToken{value: msg.value}(token);
    }

    function createNonFungibleTokenWithCustomFeesCall(
        IHederaTokenService.HederaToken memory token,
        IHederaTokenService.FixedFee[] memory fixedFees,
        IHederaTokenService.RoyaltyFee[] memory royaltyFees
    ) external payable returns (int64 responseCode, address tokenAddress) {
        return HTS.createNonFungibleTokenWithCustomFees{value: msg.value}(token, fixedFees, royaltyFees);
    }

    // Airdrops, called at the address of the HTS system contract (0x167)

    function airdropTokensCall(IHtsTransfers.TokenTransferList[] memory tokenTransfers)
        external
        returns (int32 responseCode)
    {
        return IHtsAirdrops(address(HTS)).airdropTokens(tokenTransfers);
    }

    function cancelAirdropsCall(IHtsAirdrops.PendingAirdrop[] memory pendingAirdrops)
        external
        returns (int64 responseCode)
    {
        return IHtsAirdrops(address(HTS)).cancelAirdrops(pendingAirdrops);
    }

    function claimAirdropsCall(IHtsAirdrops.PendingAirdrop[] memory pendingAirdrops)
        external
        returns (int64 responseCode)
    {
        return IHtsAirdrops(address(HTS)).claimAirdrops(pendingAirdrops);
    }

    function rejectTokensCall(address rejectingAddress, address[] memory ftTokens, IHtsAirdrops.NftId[] memory nftIds)
        external
        returns (int64 responseCode)
    {
        return IHtsAirdrops(address(HTS)).rejectTokens(rejectingAddress, ftTokens, nftIds);
    }

    // Airdrops, called at the address of the token

    function cancelAirdropFTCall(address token, address receiver) external returns (int64 responseCode) {
        return IHrcAirdrops(token).cancelAirdropFT(receiver);
    }

    function cancelAirdropNFTCall(address token, address receiver, int64 serial)
        external
        returns (int64 responseCode)
    {
        return IHrcAirdrops(token).cancelAirdropNFT(receiver, serial);
    }

    function claimAirdropFTCall(address token, address sender) external returns (int64 responseCode) {
        return IHrcAirdrops(token).claimAirdropFT(sender);
    }

    function claimAirdropNFTCall(address token, address sender, int64 serial) external returns (int64 responseCode) {
        return IHrcAirdrops(token).claimAirdropNFT(sender, serial);
    }

    function rejectTokenFTCall(address token) external returns (int64 responseCode) {
        return IHrcAirdrops(token).rejectTokenFT();
    }

    function rejectTokenNFTsCall(address token, int64[] memory serials) external returns (int64 responseCode) {
        return IHrcAirdrops(token).rejectTokenNFTs(serials);
    }

    // The redirect of a call to the token, called at the address of the HTS system contract (0x167). The HTS system
    // contract returns the result of the redirected call as it is, not the (responseCode, result) of the interface.

    function redirectForTokenCall(address token, bytes memory data) external returns (bytes memory) {
        (bool success, bytes memory result) =
            address(HTS).call(abi.encodeWithSelector(IHederaTokenService.redirectForToken.selector, token, data));
        require(success);
        return result;
    }
}
