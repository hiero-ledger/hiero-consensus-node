// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.ethereum;

import static com.hedera.node.app.hapi.utils.ethereum.EthTxData.DETERMINISTIC_DEPLOYER_TRANSACTION;
import static com.hedera.node.app.hapi.utils.ethereum.EthTxData.WEIBARS_IN_A_TINYBAR;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.esaulpaugh.headlong.rlp.RLPDecoder;
import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.esaulpaugh.headlong.rlp.RLPList;
import com.esaulpaugh.headlong.util.Integers;
import com.google.protobuf.ByteString;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData.EthTransactionType;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.hiero.base.utility.CommonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class EthTxDataTest {
    static final String SIGNATURE_ADDRESS = "a94f5374fce5edbc8e2a8697c15331677e6ebf0b";
    static final String SIGNATURE_PUBKEY = "033a514176466fa815ed481ffad09110a2d344f6c9b78c1d14afc351c3a51be33d";
    static final String RAW_TX_TYPE_0 =
            "f864012f83018000947e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc18180827653820277a0f9fbff985d374be4a55f296915002eec11ac96f1ce2df183adf992baa9390b2fa00c1e867cc960d9c74ec2e6a662b7908ec4c8cc9f3091e886bcefbeb2290fb792";
    static final String RAW_TX_TYPE_0_WITH_CHAIN_ID_11155111 =
            "f86b048503ff9aca0782520f94e64fac7f3df5ab44333ad3d3eb3fb68be43f2e8c830fffff808401546d71a026cf0758fda122862a4de71a82a3210ef7c172ee13eae42997f5d32b747ec78ca03587c5c2eee373b1e45693544edcde8dde883d2be3e211b3f0f3c840d6389c8a";
    static final String RAW_TX_TYPE_0_TRIMMED_LAST_BYTES =
            "f864012f83018000947e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc18180827653820277a0f9fbff985d374be4a55f296915002eec11ac96f1ce2df183adf992baa9390b2fa00c1e867cc960d9c74ec2e6a662b7908ec4c8cc9f3091e886bcefbeb2290000";
    // {
    //  type: 1, to: '0x000000000000000000000000000000000000052D', data: '0x123456', nonce: 5644, gasLimit: '3000000',
    //  gasPrice: '710000000000', maxPriorityFeePerGas: null, maxFeePerGas: null, value: '10000000000', chainId: '298',
    //  r: '0xabb9e9c510716df2988cf626734ee50dcd9f41d30d638220712b5fe33fe4c816',
    //  s: '0x249a72e1479b61e00d4f20308577bb63167d71b26138ee5229ca1cb3c49a2e53',
    //  v: 28, accessList: []
    // }
    static final String RAW_TX_TYPE_1 = "01" // type
                    + "f873" // total length
                    + "82012a" // chain id => 82 - 80 = 2 (hex) = 2 (dec) bytes length
                    + "82160c" // nonce  => same length
                    + "85a54f4c3c00" // gas price => 5 bytes
                    + "832dc6c0" // gas limit => 3 bytes
                    + "94000000000000000000000000000000000000052d" // to => 94 - 80 = 14 (hex) = 20 (dec) bytes
                    + "8502540be400" // value => 5 bytes
                    + "83123456" // calldata => 3 bytes
                    + "c0" // empty access list => by the RLP definitions, an empty list is encoded with c0
                    + "01" // v
                    + "a0abb9e9c510716df2988cf626734ee50dcd9f41d30d638220712b5fe33fe4c816" // r => a0 - 80 = 80 (hex) =
                    // 128 (dec) bytes
                    + "a0249a72e1479b61e00d4f20308577bb63167d71b26138ee5229ca1cb3c49a2e53" // same
            ;
    static final String RAW_TX_TYPE_2 =
            "02f87082012a022f2f83018000947e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc181880de0b6b3a764000083123456c001a0df48f2efd10421811de2bfb125ab75b2d3c44139c4642837fb1fccce911fd479a01aaf7ae92bee896651dfc9d99ae422a296bf5d9f1ca49b2d96d82b79eb112d66";

    // https://etherscan.io/tx/0x2ea19986a6866b6efd2ac292fa8132b0bbf1fcc478560525ce43d6c300323652
    static final String RAW_TX_TYPE_3 =
            "03f9049f01830837e4843b9aca0085213f9eed7283036a2b941c479675ad559dc151f6ec7ed3fbf8cee79582b680b8a43e5aa082000000000000000000000000000000000000000000000000000000000008fff2000000000000000000000000000000000000000000000000000000000016a443000000000000000000000000e64a54e2533fd126c2e452c5fab544d80e2e4eb5000000000000000000000000000000000000000000000000000000000aafdc87000000000000000000000000000000000000000000000000000000000aafde27f902c0f8dd941c479675ad559dc151f6ec7ed3fbf8cee79582b6f8c6a00000000000000000000000000000000000000000000000000000000000000000a00000000000000000000000000000000000000000000000000000000000000001a0000000000000000000000000000000000000000000000000000000000000000aa0b53127684a568b3173ae13b9f8a6016e243e63b6e8ee1178d6a717850b5d6103a0360894a13ba1a3210667c828492db98dca3e2076cc3735a920a3ca505d382bbca0a10aa54071443520884ed767b0684edf43acec528b7da83ab38ce60126562660f90141948315177ab297ba92a06054ce80a67ed4dbd7ed3af90129a00000000000000000000000000000000000000000000000000000000000000006a00000000000000000000000000000000000000000000000000000000000000007a00000000000000000000000000000000000000000000000000000000000000009a0000000000000000000000000000000000000000000000000000000000000000aa0b53127684a568b3173ae13b9f8a6016e243e63b6e8ee1178d6a717850b5d6103a0360894a13ba1a3210667c828492db98dca3e2076cc3735a920a3ca505d382bbca0a66cc928b5edb82af9bd49922954155ab7b0942694bea4ce44661d9a873fc679a0a66cc928b5edb82af9bd49922954155ab7b0942694bea4ce44661d9a873fc67aa0f652222313e28459528d920b65115c16c04f3efc82aaedc97be59f3f3792b181f89b94e64a54e2533fd126c2e452c5fab544d80e2e4eb5f884a00000000000000000000000000000000000000000000000000000000000000004a00000000000000000000000000000000000000000000000000000000000000005a0e85fd79f89ff278fc57d40aecb7947873df9f0beac531c8f71a98f630e1eab62a07686888b19bb7b75e46bb1aa328b65150743f4899443d722f0adf8e252ccda410af8c6a0014527d555d949b3afcfa246e16eb0e0aef9e9da60b7a0266f1da43b3fd8e8cfa0016d80efa350ab1fc156b505ab619bee3f6245b8f7d4d60bf11c9d8b0105b02fa00176b14180ebfaa132142ff163eb2aaf2985af7da011d195e39fe8b0faf1e960a00134da09304a6a66b691bc48d351b976203cd419778d142f19e68e904f07a5aea00181b4581a9fc316eadc58e4d6d362e316e259643913339a3e46b7c9d742ac30a00112fa6c9dfaceaff1868ef19d01c4a1da99e6e02162fe7dacf94ec441da697701a04dfd139f20fdefc834fbdce2e120ca8ed1a4688d8843df8fc2de1df8c6d0a0f3a06ec282ea1c2c55e467425c380c17f0f8ef664d8e2de8a39b18d6c83b8d6a9afa";
    static final String EIP_155_DEMO_ADDRESS = "9d8a62f656a8d1615c1294fd71e9cfb3e4855a4f";
    static final String EIP_155_DEMO_PUBKEY = "024bc2a31265153f07e70e0bab08724e6b85e217f8cd628ceb62974247bb493382";
    static final String EIP155_DEMO =
            "f86c098504a817c800825208943535353535353535353535353535353535353535880de0b6b3a76400008025a028ef61340bd939bc2195fe537567866003e1a15d3c71ff63e1590620aa636276a067cbe9d8997f761aecb703304b3800ccf555c9f3dc64214b297fb1966a3b6d83";
    // v = 27
    static final String EIP155_UNPROTECTED =
            "f8a58085174876e800830186a08080b853604580600e600039806000f350fe7fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffe03601600081602082378035828234f58015156039578182fd5b8082525050506014600cf31ba02222222222222222222222222222222222222222222222222222222222222222a02222222222222222222222222222222222222222222222222222222222222222";

    private static final long TINYBAR_GAS_PRICE = 100L;

    private static final int DETERMINISTIC_DEPLOYER_GAS_PRICE_MULTIPLIER = 100;

    @Test
    void detectsMissingCallData() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertTrue(subject.hasCallData());
        final var subjectWithEmptyData = subject.replaceCallData(new byte[0]);
        assertFalse(subjectWithEmptyData.hasCallData());
        final var subjectWithNullData = subject.replaceCallData(null);
        assertFalse(subjectWithNullData.hasCallData());
    }

    @Test
    void detectsMissingToAddress() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertTrue(subject.hasToAddress());
        final var subjectWithEmptyTo = subject.replaceTo(new byte[0]);
        assertFalse(subjectWithEmptyTo.hasToAddress());
        final var subjectWithNullTo = subject.replaceTo(null);
        assertFalse(subjectWithNullTo.hasToAddress());
    }

    @Test
    void effectiveValueIsNominalWhenReasonable() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        final var nominal = subject.value().divide(WEIBARS_IN_A_TINYBAR).longValueExact();
        assertEquals(nominal, subject.effectiveTinybarValue());
    }

    @Test
    void ethereumValueInWeibarsIsConvertedToTinybarsDroppingRemainder() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0))
                .replaceValue(
                        BigInteger.valueOf(7).multiply(WEIBARS_IN_A_TINYBAR).add(BigInteger.valueOf(9_999_999_999L)));
        assertEquals(7L, subject.getAmount());
        assertEquals(7L, subject.effectiveTinybarValue());
    }

    @Test
    void effectiveOfferedGasPriceIsNominalWhenReasonable() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        final var nominal = subject.getMaxGasAsBigInteger(TINYBAR_GAS_PRICE)
                .divide(WEIBARS_IN_A_TINYBAR)
                .longValueExact();
        assertEquals(nominal, subject.effectiveOfferedGasPriceInTinybars(TINYBAR_GAS_PRICE));
    }

    @Test
    void effectiveOfferedGasPriceIsCappedAtLongMaxValueTinybars() {
        final var base = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        final var largestLongPrice = BigInteger.valueOf(Long.MAX_VALUE)
                .multiply(WEIBARS_IN_A_TINYBAR)
                .toByteArray();
        final var firstPriceBeyondLongRange = BigInteger.valueOf(Long.MAX_VALUE)
                .add(BigInteger.ONE)
                .multiply(WEIBARS_IN_A_TINYBAR)
                .toByteArray();
        assertEquals(
                Long.MAX_VALUE,
                withGasPrice(base, largestLongPrice).effectiveOfferedGasPriceInTinybars(TINYBAR_GAS_PRICE));
        assertEquals(
                Long.MAX_VALUE,
                withGasPrice(base, firstPriceBeyondLongRange).effectiveOfferedGasPriceInTinybars(TINYBAR_GAS_PRICE));
    }

    private static EthTxData withGasPrice(final EthTxData base, final byte[] gasPrice) {
        return new EthTxData(
                base.rawTx(),
                base.type(),
                base.chainId(),
                base.nonce(),
                gasPrice,
                base.maxPriorityGas(),
                base.maxGas(),
                base.gasLimit(),
                base.to(),
                base.value(),
                base.callData(),
                base.accessList(),
                base.accessListAsRlp(),
                base.authorizationList(),
                base.authorizationListAsRlp(),
                base.recId(),
                base.v(),
                base.r(),
                base.s());
    }

    @Test
    void effectiveOfferedGasPriceAvoidsOverflow() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0))
                .replaceValue(
                        BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE).multiply(WEIBARS_IN_A_TINYBAR));
        final var expected = Long.MAX_VALUE;
        assertEquals(expected, subject.effectiveTinybarValue());
    }

    @Test
    void amountIsExactUpToLongMaxValueTinybars() {
        final var maxTinybars = BigInteger.valueOf(Long.MAX_VALUE);
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0))
                .replaceValue(maxTinybars.multiply(WEIBARS_IN_A_TINYBAR));
        assertEquals(Long.MAX_VALUE, subject.getAmount());
        assertEquals(subject.effectiveTinybarValue(), subject.getAmount());
    }

    @Test
    void amountAvoidsOverflow() {
        final var base = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        final var firstValueBeyondLongRange =
                BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE).multiply(WEIBARS_IN_A_TINYBAR);
        final var muchLargerValue = BigInteger.TWO.pow(255);
        assertEquals(
                Long.MAX_VALUE, base.replaceValue(firstValueBeyondLongRange).getAmount());
        assertEquals(Long.MAX_VALUE, base.replaceValue(muchLargerValue).getAmount());
    }

    @Test
    void extractFrontierSignature() {
        final var frontierTx = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertNotNull(frontierTx);
        assertEquals(RAW_TX_TYPE_0, HexFormat.of().formatHex(frontierTx.rawTx()));
        assertEquals(EthTxData.EthTransactionType.LEGACY_ETHEREUM, frontierTx.type());
        assertEquals("012a", HexFormat.of().formatHex(frontierTx.chainId()));
        assertTrue(frontierTx.matchesChainId(CommonUtils.unhex("012a")));
        assertFalse(frontierTx.matchesChainId(CommonUtils.unhex("a210")));
        assertEquals(1, frontierTx.nonce());
        assertEquals("2f", HexFormat.of().formatHex(frontierTx.gasPrice()));
        assertNull(frontierTx.maxPriorityGas());
        assertNull(frontierTx.maxGas());
        assertEquals(98_304L, frontierTx.gasLimit());
        assertEquals("7e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc181", HexFormat.of().formatHex(frontierTx.to()));
        assertEquals(BigInteger.ZERO, frontierTx.value());
        assertEquals("7653", HexFormat.of().formatHex(frontierTx.callData()));
        assertNull(frontierTx.accessList());
        assertEquals(0, frontierTx.recId());
        assertEquals("0277", HexFormat.of().formatHex(frontierTx.v()));
        assertEquals(
                "f9fbff985d374be4a55f296915002eec11ac96f1ce2df183adf992baa9390b2f",
                HexFormat.of().formatHex(frontierTx.r()));
        assertEquals(
                "0c1e867cc960d9c74ec2e6a662b7908ec4c8cc9f3091e886bcefbeb2290fb792",
                HexFormat.of().formatHex(frontierTx.s()));
        assertEquals(
                "9ffbd69c44cf643ed8d1e756b505e545e3b5dd3a6b5ef9da1d8eca6679706594",
                HexFormat.of().formatHex(frontierTx.getEthereumHash()));

        final var frontierSigs = EthTxSigs.extractSignatures(frontierTx);
        assertNotNull(frontierSigs);

        assertEquals(SIGNATURE_ADDRESS, HexFormat.of().formatHex(frontierSigs.address()));
        assertEquals(SIGNATURE_PUBKEY, HexFormat.of().formatHex(frontierSigs.publicKey()));
    }

    @Test
    void extractEIP155Signature() {
        final var eip155Tx = EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO));
        assertNotNull(eip155Tx);
        assertEquals(EIP155_DEMO, HexFormat.of().formatHex(eip155Tx.rawTx()));
        assertEquals(EthTxData.EthTransactionType.LEGACY_ETHEREUM, eip155Tx.type());
        assertEquals("01", HexFormat.of().formatHex(eip155Tx.chainId()));
        assertEquals(9, eip155Tx.nonce());
        assertEquals("04a817c800", HexFormat.of().formatHex(eip155Tx.gasPrice()));
        assertNull(eip155Tx.maxPriorityGas());
        assertNull(eip155Tx.maxGas());
        assertEquals(21_000L, eip155Tx.gasLimit());
        assertEquals("3535353535353535353535353535353535353535", HexFormat.of().formatHex(eip155Tx.to()));
        assertEquals(new BigInteger("0de0b6b3a7640000", 16), eip155Tx.value());
        assertEquals(0, eip155Tx.callData().length);
        assertNull(eip155Tx.accessList());
        assertEquals(0, eip155Tx.recId());
        assertEquals("25", HexFormat.of().formatHex(eip155Tx.v()));
        assertEquals(
                "28ef61340bd939bc2195fe537567866003e1a15d3c71ff63e1590620aa636276",
                HexFormat.of().formatHex(eip155Tx.r()));
        assertEquals(
                "67cbe9d8997f761aecb703304b3800ccf555c9f3dc64214b297fb1966a3b6d83",
                HexFormat.of().formatHex(eip155Tx.s()));

        final var eip155Sigs = EthTxSigs.extractSignatures(eip155Tx);
        assertNotNull(eip155Sigs);
        assertEquals(EIP_155_DEMO_ADDRESS, HexFormat.of().formatHex(eip155Sigs.address()));
        assertEquals(EIP_155_DEMO_PUBKEY, HexFormat.of().formatHex(eip155Sigs.publicKey()));
    }

    @Test
    void extractEIP155SignatureWithNegativeRecoveryIdThrowsIAE() {
        final var invalidRecoveryEip155Tx = requireNonNull(
                        EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO)))
                .replaceRecId(-1);

        final var sigs = EthTxSigs.extractSignatures(invalidRecoveryEip155Tx);

        // We changed the bytes signed in the test vector
        assertNotEquals(EIP_155_DEMO_ADDRESS, HexFormat.of().formatHex(sigs.address()));
        assertNotEquals(EIP_155_DEMO_PUBKEY, HexFormat.of().formatHex(sigs.publicKey()));
    }

    @Test
    void extractSignatureThrowsWithInvalidR() {
        final var rCurvePointAtNEip155Tx = requireNonNull(
                        EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO)))
                .replaceR(EthTxSigs.SECP256K1_CURVE_N.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> EthTxSigs.extractSignatures(rCurvePointAtNEip155Tx));
        final var rCurvePointAt0Eip155Tx = requireNonNull(
                        EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO)))
                .replaceR(BigInteger.ZERO.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> EthTxSigs.extractSignatures(rCurvePointAt0Eip155Tx));
    }

    @Test
    void extractSignatureThrowsWithInvalidS() {
        final var sCurvePointAtNEip155Tx = requireNonNull(
                        EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO)))
                .replaceS(EthTxSigs.SECP256K1_CURVE_N.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> EthTxSigs.extractSignatures(sCurvePointAtNEip155Tx));
        final var sCurvePointAt0Eip155Tx = requireNonNull(
                        EthTxData.populateEthTxData(HexFormat.of().parseHex(EIP155_DEMO)))
                .replaceS(BigInteger.ZERO.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> EthTxSigs.extractSignatures(sCurvePointAt0Eip155Tx));
    }

    @Test
    void extractBerlinSignature() {
        final var berlinTx = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_1));
        assertNotNull(berlinTx);
        assertEquals(RAW_TX_TYPE_1, HexFormat.of().formatHex(berlinTx.rawTx()));
        assertEquals(EthTxData.EthTransactionType.EIP2930, berlinTx.type());
        assertEquals("012a", HexFormat.of().formatHex(berlinTx.chainId()));
        assertEquals(5644, berlinTx.nonce());
        assertEquals("a54f4c3c00", HexFormat.of().formatHex(berlinTx.gasPrice()));
        assertNull(berlinTx.maxPriorityGas());
        assertNull(berlinTx.maxGas());
        assertEquals(3_000_000L, berlinTx.gasLimit());
        assertEquals("000000000000000000000000000000000000052d", HexFormat.of().formatHex(berlinTx.to()));
        assertEquals(new BigInteger("2540be400", 16), berlinTx.value());
        assertEquals("123456", HexFormat.of().formatHex(berlinTx.callData()));
        assertEquals("", HexFormat.of().formatHex(berlinTx.accessList()));
        assertEquals(1, berlinTx.recId());
        assertNull(berlinTx.v());
        assertEquals(
                "abb9e9c510716df2988cf626734ee50dcd9f41d30d638220712b5fe33fe4c816",
                HexFormat.of().formatHex(berlinTx.r()));
        assertEquals(
                "249a72e1479b61e00d4f20308577bb63167d71b26138ee5229ca1cb3c49a2e53",
                HexFormat.of().formatHex(berlinTx.s()));

        final var berlinSigs = EthTxSigs.extractSignatures(berlinTx);
        assertNotNull(berlinSigs);
        assertEquals(SIGNATURE_ADDRESS, HexFormat.of().formatHex(berlinSigs.address()));
        assertEquals(SIGNATURE_PUBKEY, HexFormat.of().formatHex(berlinSigs.publicKey()));
    }

    @Test
    void extractLondonSignature() {
        final var londonTx = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_2));
        assertNotNull(londonTx);
        assertEquals(RAW_TX_TYPE_2, HexFormat.of().formatHex(londonTx.rawTx()));
        assertEquals(EthTxData.EthTransactionType.EIP1559, londonTx.type());
        assertEquals("012a", HexFormat.of().formatHex(londonTx.chainId()));
        assertEquals(2, londonTx.nonce());
        assertNull(londonTx.gasPrice());
        assertEquals("2f", HexFormat.of().formatHex(londonTx.maxPriorityGas()));
        assertEquals("2f", HexFormat.of().formatHex(londonTx.maxGas()));
        assertEquals(98_304L, londonTx.gasLimit());
        assertEquals("7e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc181", HexFormat.of().formatHex(londonTx.to()));
        assertEquals(new BigInteger("0de0b6b3a7640000", 16), londonTx.value());
        assertEquals("123456", HexFormat.of().formatHex(londonTx.callData()));
        assertEquals("", HexFormat.of().formatHex(londonTx.accessList()));
        assertEquals(1, londonTx.recId());
        assertNull(londonTx.v());
        assertEquals(
                "df48f2efd10421811de2bfb125ab75b2d3c44139c4642837fb1fccce911fd479",
                HexFormat.of().formatHex(londonTx.r()));
        assertEquals(
                "1aaf7ae92bee896651dfc9d99ae422a296bf5d9f1ca49b2d96d82b79eb112d66",
                HexFormat.of().formatHex(londonTx.s()));

        final var londonSigs = EthTxSigs.extractSignatures(londonTx);
        assertNotNull(londonSigs);
        assertEquals(SIGNATURE_ADDRESS, HexFormat.of().formatHex(londonSigs.address()));
        assertEquals(SIGNATURE_PUBKEY, HexFormat.of().formatHex(londonSigs.publicKey()));
    }

    @Test
    void roundTripFrontier() {
        final var expected = HexFormat.of().parseHex(RAW_TX_TYPE_0);
        final var frontierTx = EthTxData.populateEthTxData(expected);

        assertNotNull(frontierTx);
        assertArrayEquals(expected, frontierTx.encodeTx());
    }

    @Test
    void roundTrip155() {
        final var expected = HexFormat.of().parseHex(EIP155_DEMO);
        final var tx155 = EthTxData.populateEthTxData(expected);

        assertNotNull(tx155);
        assertArrayEquals(expected, tx155.encodeTx());
    }

    @Test
    // EIP-155 adds chainId in order to prevent replay attacks. This test checks if the encoding works without the
    // chainId
    void roundTrip155UnprotectedTx() {
        final var expected = HexFormat.of().parseHex(EIP155_UNPROTECTED);
        final var tx155 = EthTxData.populateEthTxData(expected);

        assertNotNull(tx155);
        assertArrayEquals(expected, tx155.encodeTx());
    }

    @Test
    void roundTrip2930() {
        final var expected = HexFormat.of().parseHex(RAW_TX_TYPE_1);
        final var tx2930 = EthTxData.populateEthTxData(expected);

        assertNotNull(tx2930);
        assertArrayEquals(expected, tx2930.encodeTx());
    }

    @Test
    void roundTrip1559() {
        final var expected = HexFormat.of().parseHex(RAW_TX_TYPE_2);
        final var tx1559 = EthTxData.populateEthTxData(expected);

        assertNotNull(tx1559);
        assertArrayEquals(expected, tx1559.encodeTx());
    }

    @Test
    void whiteBoxDecodingErrors() {
        final var oneByte = new byte[] {1};
        final var sequentiallyEncodeOneByte = RLPEncoder.sequence(oneByte);
        final var size_13 = List.of(
                oneByte, oneByte, oneByte, oneByte, oneByte, oneByte, oneByte, oneByte, oneByte, oneByte, oneByte,
                oneByte, oneByte);
        final var size_1 = List.of(oneByte);

        // legacy TX with too many RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.list(size_13)));
        // legacy TX with too few RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.list(size_1)));
        // type 1 TX with too few RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {1}, size_1)));
        // type 1 TX with too many RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {1}, size_13)));
        // type 1 TX with not <List> Type RLP Item
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {1}, sequentiallyEncodeOneByte)));
        // type 2 TX with too many RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, size_13)));
        // type 2 TX with too few RLP entries
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, size_1)));
        // type 2 TX with not <List> Type RLP Item
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, sequentiallyEncodeOneByte)));
        // type 3 TX (blobs) are rejected (just one test case suffices)
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {3}, size_13)));
        {
            final var rawTx3 = HexFormat.of().parseHex(RAW_TX_TYPE_3);
            rawTx3[1] += 1; // now total length is wrong, thus invalid RLP encoding
            assertNull(EthTxData.populateEthTxData(rawTx3));
        }
        // Unsupported Transaction Type
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {127}, size_13)));
        // Trimmed End Bytes
        assertNull(EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0_TRIMMED_LAST_BYTES)));

        // poorly wrapped typed transaction
        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, oneByte, oneByte)));

        // Trailing bytes after a complete envelope - the mirror of "Trimmed End Bytes" above
        assertNull(EthTxData.populateEthTxData(withSuffix(HexFormat.of().parseHex(RAW_TX_TYPE_0), new byte[] {0})));
    }

    /// Returns `data || suffix`.
    private static byte[] withSuffix(final byte[] data, final byte[] suffix) {
        final var suffixed = Arrays.copyOf(data, data.length + suffix.length);
        System.arraycopy(suffix, 0, suffixed, data.length, suffix.length);
        return suffixed;
    }

    /**
     * Bytes past the end of the RLP envelope must be rejected outright, never left unread.
     *
     * <p>EIP-2718 requires the envelope to consume its whole input, and {@code ethereum_data} is specified as
     * the complete transaction data. Since a record's {@code ethereum_hash} is {@code keccak256} of exactly
     * those bytes, tolerating a longer framing would make the recorded hash depend on the framing rather than
     * on the transaction: the fields, the signer and the operation would all be unchanged.
     *
     * <p>{@code 00}, {@code 01}, {@code 80} and {@code c0} are each well-formed RLP items on their own, so
     * those are the trailers that parse cleanly and would slip past a weaker check. {@code ff} and
     * {@code deadbeef} are malformed, covering the case where the trailer itself provokes a decoder error.
     *
     * @param suffixHex the hex-encoded trailer appended to each canonical transaction
     */
    @ParameterizedTest(name = "suffix=0x{0}")
    @ValueSource(strings = {"00", "01", "80", "c0", "ff", "deadbeef", "ffffffffffffffffffffffff"})
    void rejectsTrailingBytesAfterEnvelope(final String suffixHex) {
        final var suffix = HexFormat.of().parseHex(suffixHex);
        for (final var canonicalHex : List.of(
                RAW_TX_TYPE_0,
                RAW_TX_TYPE_0_WITH_CHAIN_ID_11155111,
                RAW_TX_TYPE_1,
                RAW_TX_TYPE_2,
                EIP155_DEMO,
                EIP155_UNPROTECTED)) {
            final var canonical = HexFormat.of().parseHex(canonicalHex);
            assertNotNull(EthTxData.populateEthTxData(canonical), () -> canonicalHex + " must still parse");
            assertNull(
                    EthTxData.populateEthTxData(withSuffix(canonical, suffix)),
                    () -> canonicalHex + " with trailing 0x" + suffixHex + " must be rejected");
        }
    }

    /// A transaction's `ethereum_hash` must be fixed by the signed envelope alone.
    @Test
    void ethereumHashIsKeccakOfTheCanonicalEnvelope() {
        for (final var canonicalHex :
                List.of(RAW_TX_TYPE_0, RAW_TX_TYPE_1, RAW_TX_TYPE_2, EIP155_DEMO, EIP155_UNPROTECTED)) {
            final var canonical = HexFormat.of().parseHex(canonicalHex);
            final var parsed = requireNonNull(EthTxData.populateEthTxData(canonical));
            assertArrayEquals(MiscCryptoUtils.keccak256DigestOf(canonical), parsed.getEthereumHash(), canonicalHex);
        }
    }

    /// Guards the boundary from the accepting side: a programmatically built type-2 envelope parses, and the
    /// same bytes plus one trailing zero do not. The other fixtures are hard-coded hex, so this is the only
    /// case that proves the check tracks the encoded length rather than a fixture's known size.
    @Test
    void acceptsBuiltTypedEnvelopeButRejectsItWithOneTrailingByte() {
        final var canonical = RLPEncoder.sequence(new byte[] {2}, Arrays.asList(normalRlpData()));

        assertNotNull(EthTxData.populateEthTxData(canonical));
        assertNull(EthTxData.populateEthTxData(Arrays.copyOf(canonical, canonical.length + 1)));
    }

    Object[] normalRlpData() {
        final var oneByte = new byte[] {1};
        final var emptyObjectArray = new Object[] {};
        return new Object[] {
            oneByte, oneByte, oneByte, oneByte,
            oneByte, oneByte, oneByte, oneByte,
            emptyObjectArray, oneByte, oneByte, oneByte
        };
    }

    @Test
    void parsingErrors() {
        final var wrongData = HexFormat.of()
                .formatHex(ByteString.copyFromUtf8("wrong").toByteArray())
                .getBytes();
        final var negativeInteger = Integers.toBytes(Long.MIN_VALUE);

        // invalid nonce
        var normalData = normalRlpData();
        normalData[1] = wrongData;
        final var invalidNonceData = Arrays.asList(normalData);

        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, invalidNonceData)));

        // invalid gasLimit: too large
        normalData = normalRlpData();
        normalData[4] = wrongData;
        final var invalidGasLimitData = Arrays.asList(normalData);

        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, invalidGasLimitData)));

        // invalid gaslimit: negative
        normalData = normalRlpData();
        normalData[4] = negativeInteger;
        final var invalidGasDataNegative = Arrays.asList(normalData);

        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, invalidGasDataNegative)));

        // invalid yParity
        normalData = normalRlpData();
        normalData[9] = wrongData;
        final var invalidRecIdData = Arrays.asList(normalData);

        assertNull(EthTxData.populateEthTxData(RLPEncoder.sequence(new byte[] {2}, invalidRecIdData)));

        // zero length data
        assertNull(EthTxData.populateEthTxData(new byte[0]));
    }

    @Test
    void roundTripTests() {
        EthTxData parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertNotNull(parsed);
        assertArrayEquals(HexFormat.of().parseHex(RAW_TX_TYPE_0), parsed.encodeTx());

        parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_1));
        assertNotNull(parsed);
        assertArrayEquals(HexFormat.of().parseHex(RAW_TX_TYPE_1), parsed.encodeTx());

        parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_2));
        assertNotNull(parsed);
        assertArrayEquals(HexFormat.of().parseHex(RAW_TX_TYPE_2), parsed.encodeTx());
    }

    @Test
    void replaceEip2390CallData() {
        final var parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_1));
        assertNotNull(parsed);
        final var noCallData = parsed.replaceCallData(new byte[0]);
        assertArrayEquals(
                HexFormat.of()
                        .parseHex(
                                RAW_TX_TYPE_1
                                        .replace("f873", "f870") // tx is shorter
                                        .replace("83123456", "80") // calldata changed
                                ),
                noCallData.encodeTx());
    }

    @Test
    void replaceCallData() {
        final var parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_2));
        assertNotNull(parsed);
        final var noCallData = parsed.replaceCallData(new byte[0]);
        assertArrayEquals(
                HexFormat.of()
                        .parseHex(RAW_TX_TYPE_2
                                .replace("f870", "f86d") // tx is shorter
                                .replace("83123456", "80")), // calldata changed
                noCallData.encodeTx());
    }

    @Test
    void amountInTinyBars() {
        final var oneByte = new byte[] {1};
        final EthTxData tinybarTx = new EthTxData(
                oneByte,
                EthTxData.EthTransactionType.EIP2930,
                oneByte,
                1,
                oneByte,
                oneByte,
                oneByte,
                1,
                oneByte,
                WEIBARS_IN_A_TINYBAR,
                oneByte,
                null,
                null,
                null,
                null,
                1,
                oneByte,
                oneByte,
                oneByte);
        assertEquals(1L, tinybarTx.getAmount());
    }

    @Test
    void toStringHashAndEquals() {
        final var parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_2));
        assertNotNull(parsed);
        final var parsedAgain = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_2));
        assertNotNull(parsedAgain);
        final var parsed0 = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertNotNull(parsed0);
        assertDoesNotThrow(parsed::toString);
        assertDoesNotThrow(parsed0::toString);
        assertDoesNotThrow(parsed::hashCode);
        assertDoesNotThrow(parsed0::hashCode);

        assertEquals(parsed, parsedAgain);
        assertNotEquals(parsed, parsed0);
    }

    @Test
    void toStringHashAndEqualsType1() {
        final var parsed = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_1));
        assertNotNull(parsed);
        final var parsedAgain = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_1));
        assertNotNull(parsedAgain);
        final var parsed0 = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0));
        assertNotNull(parsed0);
        assertDoesNotThrow(parsed::toString);
        assertDoesNotThrow(parsed0::toString);
        assertDoesNotThrow(parsed::hashCode);
        assertDoesNotThrow(parsed0::hashCode);

        assertEquals(parsed, parsedAgain);
        assertNotEquals(parsed, parsed0);
    }

    @Test
    void populatesAccessListAsRlpCorrectly() {
        final byte[] encodedAccessList = RLPEncoder.list(
                RLPEncoder.list(RLPEncoder.sequence("key1".getBytes(), "value1".getBytes())),
                RLPEncoder.list(RLPEncoder.sequence("key2".getBytes(), "value2".getBytes())));
        final RLPList rlpList = RLPDecoder.RLP_STRICT.wrapList(encodedAccessList);
        final Object[] accessListAsRlp = rlpList.elements().stream()
                .map(e -> e.isList() ? e.asRLPList().elements().toArray() : e.data())
                .toArray();

        final var ethTxData = new EthTxData(
                new byte[] {1},
                EthTxData.EthTransactionType.EIP1559,
                new byte[] {1},
                1L,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1},
                100L,
                new byte[] {1},
                BigInteger.TEN,
                new byte[] {1},
                new byte[] {1},
                accessListAsRlp,
                null,
                null,
                0,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1});
        assertArrayEquals(accessListAsRlp, ethTxData.accessListAsRlp());
    }

    @Test
    void equalsConsidersAccessListAsRlp() {
        final byte[] encodedAccessList = RLPEncoder.list(new Object[] {
            RLPEncoder.list(new Object[] {RLPEncoder.sequence("key1".getBytes(), "value1".getBytes())})
        });
        final byte[] differentEncodedAccessList = RLPEncoder.list(new Object[] {
            RLPEncoder.list(new Object[] {RLPEncoder.sequence("key2".getBytes(), "value2".getBytes())})
        });

        final RLPList rlpList = RLPDecoder.RLP_STRICT.wrapList(encodedAccessList);
        final RLPList differentRlpList = RLPDecoder.RLP_STRICT.wrapList(differentEncodedAccessList);

        final Object[] accessListAsRlp = rlpList.elements().stream()
                .map(e -> e.isList() ? e.asRLPList().elements().toArray() : e.data())
                .toArray();

        final Object[] differentAccessListAsRlp = differentRlpList.elements().stream()
                .map(e -> e.isList() ? e.asRLPList().elements().toArray() : e.data())
                .toArray();

        final var ethTxData = new EthTxData(
                new byte[] {1},
                EthTxData.EthTransactionType.EIP1559,
                new byte[] {1},
                1L,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1},
                100L,
                new byte[] {1},
                BigInteger.TEN,
                new byte[] {1},
                new byte[] {1},
                accessListAsRlp,
                null,
                null,
                0,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1});

        final var ethTxDataWithDifferentAccessList = new EthTxData(
                new byte[] {1},
                EthTxData.EthTransactionType.EIP1559,
                new byte[] {1},
                1L,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1},
                100L,
                new byte[] {1},
                BigInteger.TEN,
                new byte[] {1},
                new byte[] {1},
                differentAccessListAsRlp,
                null,
                null,
                0,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1});
        assertNotEquals(ethTxData, ethTxDataWithDifferentAccessList);

        final var theSameEthTxData = new EthTxData(
                new byte[] {1},
                EthTxData.EthTransactionType.EIP1559,
                new byte[] {1},
                1L,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1},
                100L,
                new byte[] {1},
                BigInteger.TEN,
                new byte[] {1},
                new byte[] {1},
                accessListAsRlp,
                null,
                null,
                0,
                new byte[] {1},
                new byte[] {1},
                new byte[] {1});
        assertEquals(ethTxData, theSameEthTxData);
    }

    @Test
    void encodeRlpListEncodesAccessListItemWithThreeEmptyNestedLists() {
        final Object[] encodedAccessList = new Object[] {
            new Object[] {
                new Object[] {new Object[] {RLPEncoder.list("invalid_key".getBytes(), "invalid_value".getBytes())}}
            }
        };
        final var oneByte = new byte[] {1};
        final byte[] raw = RLPEncoder.sequence(
                Integers.toBytes(0x02),
                List.of(
                        oneByte,
                        oneByte,
                        oneByte,
                        oneByte,
                        Integers.toBytes(100),
                        oneByte,
                        Integers.toBytesUnsigned(BigInteger.ZERO),
                        new byte[] {},
                        encodedAccessList,
                        Integers.toBytes(27),
                        oneByte,
                        oneByte));

        assertNull(EthTxData.populateEthTxData(raw));
    }

    @Test
    void maxGasIsPositive() {
        final var oneByte = new byte[] {1};
        // high bit of most significant byte is zero
        // 45 tinybar as weibar
        final var smallGasPrice = HexFormat.of().parseHex("68c6171400");
        // high bit of most significant byte is one
        // 71 tinybar as weibar
        final var largeGasPrice = HexFormat.of().parseHex("a54f4c3c00");

        for (final var type : EthTxData.EthTransactionType.values()) {
            for (final var gasPrice : List.of(smallGasPrice, largeGasPrice)) {
                final EthTxData testTransaction = new EthTxData(
                        oneByte,
                        type,
                        oneByte,
                        1,
                        gasPrice,
                        gasPrice,
                        gasPrice,
                        1,
                        oneByte,
                        BigInteger.ONE,
                        oneByte,
                        oneByte,
                        null,
                        null,
                        null,
                        1,
                        oneByte,
                        oneByte,
                        oneByte);
                assertTrue(
                        testTransaction.getMaxGasAsBigInteger(TINYBAR_GAS_PRICE).compareTo(BigInteger.ZERO) > 0);
            }
        }
    }

    @Test
    void maxGasForDeterministicDeployerIsAsExpected() {
        final var oneByte = new byte[] {1};
        // 45 tinybar as weibar
        final var smallGasPrice = HexFormat.of().parseHex("68c6171400");
        final var type = EthTransactionType.LEGACY_ETHEREUM;
        final EthTxData testTransaction = new EthTxData(
                DETERMINISTIC_DEPLOYER_TRANSACTION,
                type,
                oneByte,
                1,
                smallGasPrice,
                smallGasPrice,
                smallGasPrice,
                1,
                oneByte,
                BigInteger.ONE,
                oneByte,
                oneByte,
                null,
                null,
                null,
                1,
                oneByte,
                oneByte,
                oneByte);
        assertEquals(
                0,
                testTransaction
                        .getMaxGasAsBigInteger(TINYBAR_GAS_PRICE)
                        .compareTo(BigInteger.valueOf(45)
                                .multiply(BigInteger.valueOf(DETERMINISTIC_DEPLOYER_GAS_PRICE_MULTIPLIER))
                                .multiply(WEIBARS_IN_A_TINYBAR)));
    }

    @ParameterizedTest
    @EnumSource(EthTransactionType.class)
    void bigPositiveValueWithDifferentTypes(final EthTransactionType type) {
        final var bigValue = BigInteger.valueOf(Long.MAX_VALUE);

        final var oneByte = new byte[] {1};
        final var authListObject = new Object[] {new Object[] {oneByte}};
        final EthTxData ethTxData = new EthTxData(
                oneByte,
                type,
                oneByte,
                1,
                oneByte,
                oneByte,
                oneByte,
                1,
                oneByte,
                bigValue,
                oneByte,
                null,
                null,
                oneByte,
                authListObject,
                1,
                oneByte,
                oneByte,
                oneByte);
        final var encoded = ethTxData.encodeTx();

        final var populateEthTxData = EthTxData.populateEthTxData(encoded);

        assertNotNull(populateEthTxData);
        assertEquals(bigValue, populateEthTxData.value());
    }

    @Test
    void populateEthTxDataComparedToUnsignedByteArrayNoExtraByteAdded() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0_WITH_CHAIN_ID_11155111));
        final byte[] passingChainId = EthTxData.asUnsignedByteArray(BigInteger.valueOf(11155111L));
        assertNotNull(subject);
        assertEquals(HexFormat.of().formatHex(subject.chainId()), HexFormat.of().formatHex(passingChainId));
    }

    @Test
    // In this scenario we are adding unexpected byte at the beginning of the bytes array.
    // Issue is better described here: https://github.com/hashgraph/hedera-services/issues/15953
    void populateEthTxDataComparedToSignedByteArrayExtraByteAdded() {
        final var subject = EthTxData.populateEthTxData(HexFormat.of().parseHex(RAW_TX_TYPE_0_WITH_CHAIN_ID_11155111));
        final byte[] failingChainId = BigInteger.valueOf(11155111L).toByteArray();
        assertNotNull(subject);
        assertNotEquals(
                HexFormat.of().formatHex(subject.chainId()), HexFormat.of().formatHex(failingChainId));
    }

    @ParameterizedTest(name = "v={0}")
    @ValueSource(ints = {0, 1, 26, 29, 34})
    // Legacy `v` byte values that are neither EIP-155 protected (v >= 35, derived from
    // v = chainId*2 + 35|36) nor pre-EIP-155 unprotected (v == 27 or 28) — i.e. v in
    // {0..26} ∪ {29..34} — used to leave chainId() as null, which could NPE downstream.
    // After the fix populateEthTxData derives a phantom chainId that doesn't match any
    // real Hedera network, so matchesChainId returns false and HevmTransactionFactory
    // rejects with WRONG_CHAIN_ID instead of NPE'ing.
    void testChainIdCanNotBeNullForLegacyV(final int vInt) {
        // RLP canonical encoding of zero is the empty byte string
        final byte[] v = (vInt == 0) ? new byte[0] : new byte[] {(byte) vInt};
        EthTxData legacyTxData = EthTxData.populateEthTxData(legacyRawTxWithV(v));
        assertChainIdInEthTxDataDoesNotMatchHedera(legacyTxData);
    }

    @Test
    // When `v` exceeds a signed long (bitLength >= Long.SIZE), deriveChainId falls back to
    // BigInteger arithmetic. Exercises the defensive else branch — malformed RLP with an
    // oversized `v` must not NPE and must not pass chainId validation.
    void oversizedVUsesBigIntegerFallbackAndDoesNotMatchHedera() {
        // 9 bytes of 0xFF → bitLength = 72, exceeding Long.SIZE; forces the BigInteger fallback.
        final byte[] v = new byte[] {
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF
        };
        EthTxData legacyTxData = EthTxData.populateEthTxData(legacyRawTxWithV(v));
        assertChainIdInEthTxDataDoesNotMatchHedera(legacyTxData);
    }

    // Builds a 9-element legacy ethereum tx RLP with a fixed fixture, varying only the `v` byte field.
    private static byte[] legacyRawTxWithV(final byte[] v) {
        final byte[] nonce = Integers.toBytes(1);
        final byte[] gasPrice = new byte[] {0x2f};
        final byte[] gasLimit = Integers.toBytes(98_304L);
        final byte[] to = HexFormat.of().parseHex("7e3a9eaf9bcc39e2ffa38eb30bf7a93feacbc181");
        final byte[] value = new byte[0];
        final byte[] callData = new byte[] {0x76, 0x53};
        final byte[] r = HexFormat.of().parseHex("f9fbff985d374be4a55f296915002eec11ac96f1ce2df183adf992baa9390b2f");
        final byte[] s = HexFormat.of().parseHex("0c1e867cc960d9c74ec2e6a662b7908ec4c8cc9f3091e886bcefbeb2290fb792");
        return RLPEncoder.list(List.of(nonce, gasPrice, gasLimit, to, value, callData, v, r, s));
    }

    // Asserts the parsed legacy tx has a phantom chainId that doesn't match any Hedera network
    // (HIP-26: 295 mainnet, 296 testnet, 297 previewnet) — i.e. matchesChainId returns false,
    // which means HevmTransactionFactory rejects it as WRONG_CHAIN_ID rather than NPE'ing.
    private static void assertChainIdInEthTxDataDoesNotMatchHedera(final EthTxData subject) {
        assertNotNull(subject);
        assertEquals(EthTxData.EthTransactionType.LEGACY_ETHEREUM, subject.type());
        for (final long hederaChainId : new long[] {295L, 296L, 297L}) {
            assertFalse(
                    subject.matchesChainId(Integers.toBytes(hederaChainId)),
                    "phantom chainId unexpectedly matched Hedera chainId " + hederaChainId);
        }
    }

    @Test
    // The compact constructor enforces the parser invariant: chainId must never be null.
    void constructorRejectsNullChainId() {
        assertThrows(
                NullPointerException.class,
                () -> new EthTxData(
                        null,
                        EthTransactionType.LEGACY_ETHEREUM,
                        null, // chainId must not be null
                        1L,
                        new byte[0],
                        null,
                        null,
                        1L,
                        new byte[0],
                        BigInteger.ZERO,
                        new byte[0],
                        null,
                        null,
                        null,
                        null,
                        0,
                        new byte[0],
                        new byte[0],
                        new byte[0]));
    }
}
