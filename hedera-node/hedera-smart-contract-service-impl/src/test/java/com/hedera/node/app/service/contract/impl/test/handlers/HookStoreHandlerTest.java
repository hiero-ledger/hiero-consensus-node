// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.EMPTY_EVM_HOOK_STORAGE_UPDATE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.EVM_HOOK_STORAGE_UPDATE_BYTES_TOO_LONG;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_HOOK_ID;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.BDDMockito.given;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.HookEntityId;
import com.hedera.hapi.node.base.HookId;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.hooks.EvmHookMappingEntries;
import com.hedera.hapi.node.hooks.EvmHookMappingEntry;
import com.hedera.hapi.node.hooks.EvmHookStorageSlot;
import com.hedera.hapi.node.hooks.EvmHookStorageUpdate;
import com.hedera.hapi.node.hooks.HookStoreTransactionBody;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.fees.context.SimpleFeeContextImpl;
import com.hedera.node.app.service.contract.impl.handlers.HookStoreHandler;
import com.hedera.node.app.spi.fees.FeeContext;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import org.assertj.core.api.Assertions;
import org.hiero.hapi.fees.FeeResult;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.ExtraFeeDefinition;
import org.hiero.hapi.support.fees.ExtraFeeReference;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;
import org.hiero.hapi.support.fees.ServiceFeeSchedule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class HookStoreHandlerTest {
    private static final long TINYCENTS_PER_UPDATE = 50_000_000L;
    private static final Bytes ONE = Bytes.wrap(new byte[] {1});
    private static final ContractID EVM_ADDRESS_OWNER = ContractID.newBuilder()
            .evmAddress(Bytes.fromHex("abcdefabcdefabcdefabcdefabcdefabcdefabcd"))
            .build();
    private static final List<EvmHookStorageUpdate> ONE_SLOT_UPDATE = List.of(EvmHookStorageUpdate.newBuilder()
            .storageSlot(EvmHookStorageSlot.DEFAULT)
            .build());

    @Mock
    private FeeContext feeContext;

    @Mock
    private FeeResult feeResult;

    @Mock
    private PureChecksContext pureChecksContext;

    private final HookStoreHandler subject = new HookStoreHandler();

    @Test
    void contractOwnerWithoutANumberFailsPureChecks() {
        assertEquals(INVALID_HOOK_ID, pureChecksFailureFor(EVM_ADDRESS_OWNER, ONE_SLOT_UPDATE));
        assertEquals(INVALID_HOOK_ID, pureChecksFailureFor(ContractID.DEFAULT, ONE_SLOT_UPDATE));
    }

    @Test
    void numericContractOwnerPassesPureChecks() {
        given(pureChecksContext.body())
                .willReturn(hookStoreOwnedBy(
                        ContractID.newBuilder().contractNum(1001L).build(), ONE_SLOT_UPDATE));

        assertDoesNotThrow(() -> new HookStoreHandler().pureChecks(pureChecksContext));
    }

    @Test
    void contractOwnerWithoutANumberKeepsAnEarlierFailureStatus() {
        assertEquals(EMPTY_EVM_HOOK_STORAGE_UPDATE, pureChecksFailureFor(EVM_ADDRESS_OWNER, List.of()));
    }

    private ResponseCodeEnum pureChecksFailureFor(
            final ContractID owner, final List<EvmHookStorageUpdate> storageUpdates) {
        given(pureChecksContext.body()).willReturn(hookStoreOwnedBy(owner, storageUpdates));
        return assertThrows(PreCheckException.class, () -> new HookStoreHandler().pureChecks(pureChecksContext))
                .responseCode();
    }

    private static TransactionBody hookStoreOwnedBy(
            final ContractID owner, final List<EvmHookStorageUpdate> storageUpdates) {
        final var hookId = HookId.newBuilder()
                .entityId(HookEntityId.newBuilder().contractId(owner).build())
                .hookId(1L)
                .build();
        return TransactionBody.newBuilder()
                .hookStore(HookStoreTransactionBody.newBuilder()
                        .hookId(hookId)
                        .storageUpdates(storageUpdates)
                        .build())
                .build();
    }

    @Test
    void simpleFeeCalculatorSimplyScalesBaseByCount() {
        final var op = HookStoreTransactionBody.newBuilder()
                .hookId(HookId.DEFAULT)
                .storageUpdates(List.of(
                        EvmHookStorageUpdate.newBuilder()
                                .storageSlot(EvmHookStorageSlot.DEFAULT)
                                .build(),
                        EvmHookStorageUpdate.newBuilder()
                                .mappingEntries(EvmHookMappingEntries.newBuilder()
                                        .entries(List.of(EvmHookMappingEntry.DEFAULT, EvmHookMappingEntry.DEFAULT))
                                        .build())
                                .build()))
                .build();
        final var tx = TransactionBody.newBuilder().hookStore(op).build();
        final var hookFeeSchedule = ServiceFeeSchedule.newBuilder()
                .schedule(ServiceFeeDefinition.newBuilder()
                        .name(HederaFunctionality.HOOK_STORE)
                        .baseFee(0)
                        .extras(ExtraFeeReference.newBuilder()
                                .name(Extra.HOOK_SLOT_UPDATE)
                                .includedCount(1)
                                .build())
                        .build())
                .build();
        final var feeSchedule = FeeSchedule.newBuilder()
                .services(List.of(hookFeeSchedule))
                .extras(ExtraFeeDefinition.newBuilder()
                        .name(Extra.HOOK_SLOT_UPDATE)
                        .fee(500000000L)
                        .build())
                .build();
        final var subject = new HookStoreHandler.FeeCalculator();

        final var feeResult = new FeeResult();
        subject.accumulateServiceFee(tx, new SimpleFeeContextImpl(feeContext, null), feeResult, feeSchedule);
        Assertions.assertThat(feeResult.getServiceTotalTinycents()).isEqualTo(1000000000L);
    }

    @Test
    void pureChecksAcceptsMappingEntryWithMinimalKey() {
        givenMappingEntry(EvmHookMappingEntry.newBuilder()
                .key(Bytes.wrap(new byte[] {1, 2}))
                .value(ONE)
                .build());

        assertThatCode(() -> subject.pureChecks(pureChecksContext)).doesNotThrowAnyException();
    }

    @Test
    void pureChecksAcceptsMappingEntryWithLongPreimageWithLeadingZeros() {
        givenMappingEntry(EvmHookMappingEntry.newBuilder()
                .preimage(Bytes.wrap(new byte[40]))
                .value(ONE)
                .build());

        assertThatCode(() -> subject.pureChecks(pureChecksContext)).doesNotThrowAnyException();
    }

    @Test
    void pureChecksRejectsMappingEntryKeyLongerThanWord() {
        final var key = new byte[33];
        key[0] = 1;
        givenMappingEntry(
                EvmHookMappingEntry.newBuilder().key(Bytes.wrap(key)).value(ONE).build());

        assertThatThrownBy(() -> subject.pureChecks(pureChecksContext))
                .isInstanceOf(PreCheckException.class)
                .extracting(e -> ((PreCheckException) e).responseCode())
                .isEqualTo(EVM_HOOK_STORAGE_UPDATE_BYTES_TOO_LONG);
    }

    @Test
    void pureChecksStillAcceptsMappingEntryKeyWithLeadingZeros() {
        givenMappingEntry(EvmHookMappingEntry.newBuilder()
                .key(Bytes.wrap(new byte[] {0, 1}))
                .value(ONE)
                .build());

        assertThatCode(() -> subject.pureChecks(pureChecksContext)).doesNotThrowAnyException();
    }

    @Test
    void pureChecksAcceptsMappingEntryKeyOfExactlyOneWord() {
        final var key = new byte[32];
        key[0] = 1;
        givenMappingEntry(
                EvmHookMappingEntry.newBuilder().key(Bytes.wrap(key)).value(ONE).build());

        assertThatCode(() -> subject.pureChecks(pureChecksContext)).doesNotThrowAnyException();
    }

    @Test
    void pureChecksRejectsMappingEntryWithoutKeyOrPreimage() {
        givenMappingEntry(EvmHookMappingEntry.newBuilder().value(ONE).build());

        assertThatThrownBy(() -> subject.pureChecks(pureChecksContext))
                .isInstanceOf(PreCheckException.class)
                .extracting(e -> ((PreCheckException) e).responseCode())
                .isEqualTo(EMPTY_EVM_HOOK_STORAGE_UPDATE);
    }

    private void givenMappingEntry(final EvmHookMappingEntry entry) {
        final var op = HookStoreTransactionBody.newBuilder()
                .hookId(HookId.newBuilder()
                        .entityId(HookEntityId.newBuilder()
                                .accountId(AccountID.newBuilder().accountNum(1001L)))
                        .hookId(1L))
                .storageUpdates(EvmHookStorageUpdate.newBuilder()
                        .mappingEntries(EvmHookMappingEntries.newBuilder()
                                .mappingSlot(Bytes.EMPTY)
                                .entries(entry))
                        .build())
                .build();
        given(pureChecksContext.body())
                .willReturn(TransactionBody.newBuilder().hookStore(op).build());
    }
}
