// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.file.impl.test.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.ENTITY_NOT_ALLOWED_TO_DELETE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_FILE_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.UNAUTHORIZED;
import static com.hedera.node.app.service.file.impl.schemas.V0490FileSchema.FILES_STATE_ID;
import static com.hedera.node.app.spi.fixtures.Assertions.assertThrowsPreCheck;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatCode;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.assertj.core.api.AssertionsForClassTypes.catchThrowable;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mock.Strictness.LENIENT;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.file.SystemUndeleteTransactionBody;
import com.hedera.hapi.node.state.file.File;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.file.ReadableFileStore;
import com.hedera.node.app.service.file.impl.ReadableFileStoreImpl;
import com.hedera.node.app.service.file.impl.WritableFileStore;
import com.hedera.node.app.service.file.impl.handlers.FileSystemUndeleteHandler;
import com.hedera.node.app.service.file.impl.test.FileTestBase;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.app.workflows.TransactionChecker;
import com.hedera.node.app.workflows.dispatcher.TransactionDispatcher;
import com.hedera.node.app.workflows.prehandle.PreHandleContextImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FileSystemUndeleteTest extends FileTestBase {

    @Mock
    private ReadableAccountStore accountStore;

    @Mock
    private ReadableFileStoreImpl mockStore;

    @Mock
    private FileSystemUndeleteHandler subject;

    @Mock(strictness = LENIENT)
    private PreHandleContext preHandleContext;

    @Mock
    private Instant instant;

    @Mock(strictness = Mock.Strictness.LENIENT)
    protected TransactionDispatcher mockDispatcher;

    @Mock(strictness = Mock.Strictness.LENIENT)
    protected ReadableStoreFactory mockStoreFactory;

    @Mock
    private PureChecksContext context;

    @Mock
    private NodeInfo creatorInfo;

    @Mock
    private TransactionChecker transactionChecker;

    private static final long PRE_SYSTEM_DELETE_EXPIRY = 2_345_678L;

    protected Configuration testConfig;

    @BeforeEach
    void setUp() {
        mockStore = mock(ReadableFileStoreImpl.class);
        subject = new FileSystemUndeleteHandler();

        writableFileState = writableFileStateWithOneKey();
        given(writableStates.<FileID, File>get(FILES_STATE_ID)).willReturn(writableFileState);
        testConfig = HederaTestConfigBuilder.createConfig();
        writableStore = new WritableFileStore(writableStates, writableEntityCounters);
        lenient().when(preHandleContext.configuration()).thenReturn(testConfig);
        lenient().when(handleContext.configuration()).thenReturn(testConfig);
        when(mockStoreFactory.readableStore(ReadableFileStore.class)).thenReturn(mockStore);
        when(mockStoreFactory.readableStore(ReadableAccountStore.class)).thenReturn(accountStore);
    }

    @Test
    @DisplayName("pureChecks throws exception when file id is null")
    void testPureChecksThrowsExceptionWhenFileIdIsNull() {
        SystemUndeleteTransactionBody transactionBody = mock(SystemUndeleteTransactionBody.class);
        TransactionBody transaction = mock(TransactionBody.class);
        given(transaction.systemUndeleteOrThrow()).willReturn(transactionBody);
        given(transactionBody.fileID()).willReturn(null);
        given(context.body()).willReturn(transaction);

        assertThatThrownBy(() -> subject.pureChecks(context)).isInstanceOf(PreCheckException.class);
    }

    @Test
    @DisplayName("pureChecks does not throw exception when file id is not null")
    void testPureChecksDoesNotThrowExceptionWhenFileIdIsNotNull() {
        given(context.body()).willReturn(newFileUnDeleteTxn());

        assertThatCode(() -> subject.pureChecks(context)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("File not found returns error")
    void fileIdNotFound() throws PreCheckException {
        // given:
        mockPayerLookup();
        given(mockStore.getFileMetadata(notNull())).willReturn(null);
        final var context = new PreHandleContextImpl(
                mockStoreFactory, newFileUnDeleteTxn(), testConfig, mockDispatcher, transactionChecker, creatorInfo);

        // when:
        assertThrowsPreCheck(() -> subject.preHandle(context), INVALID_FILE_ID);
    }

    @Test
    @DisplayName("Fails handle if file doesn't exist")
    void fileDoesntExist() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());

        writableFileState = emptyWritableFileState();
        given(writableStates.<FileID, File>get(FILES_STATE_ID)).willReturn(writableFileState);
        writableStore = new WritableFileStore(writableStates, writableEntityCounters);
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        HandleException thrown = (HandleException) catchThrowable(() -> subject.handle(handleContext));
        assertThat(thrown.getStatus()).isEqualTo(INVALID_FILE_ID);
    }

    @Test
    @DisplayName("Fails handle if the file is a system file")
    void fileIsNotSystemFile() {
        given(handleContext.body()).willReturn(newSystemDeleteTxn());

        final var existingFile = writableStore.get(fileId);
        assertThat(existingFile).isPresent();
        assertThat(existingFile.get().deleted()).isFalse();
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        HandleException thrown = (HandleException) catchThrowable(() -> subject.handle(handleContext));
        assertThat(thrown.getStatus()).isEqualTo(ENTITY_NOT_ALLOWED_TO_DELETE);
    }

    @Test
    @DisplayName("Fails handle if keys doesn't exist on file system to be deleted")
    void keysDoesntExist() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());
        file = new File(fileId, expirationTime, null, Bytes.wrap(contents), memo, false, 0L);

        writableFileState = writableFileStateWithOneKey();
        given(writableStates.<FileID, File>get(FILES_STATE_ID)).willReturn(writableFileState);
        writableStore = new WritableFileStore(writableStates, writableEntityCounters);
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        HandleException thrown = (HandleException) catchThrowable(() -> subject.handle(handleContext));
        assertThat(thrown.getStatus()).isEqualTo(UNAUTHORIZED);
    }

    @Test
    @DisplayName("Handle works as expected and file  deleted when time is expired(less than epoch second)")
    void handleWorksAsExpectedWhenExpirationTimeIsExpired() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());
        givenFileInStore(systemDeletedFile());

        final var existingFile = writableStore.get(fileId);
        assertThat(existingFile).isPresent();
        assertThat(existingFile.get().deleted()).isTrue();
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        lenient().when(handleContext.consensusNow()).thenReturn(instant);
        lenient().when(instant.getEpochSecond()).thenReturn(existingFile.get().expirationSecond() + 100);
        subject.handle(handleContext);

        final var changedFile = writableStore.get(fileId);

        assertThat(changedFile).isEqualTo(Optional.empty());
    }

    @Test
    @DisplayName("Handle works as expected and the system-deleted file is marked as undeleted")
    void handleWorksAsExpectedWhenExpirationTimeIsNotExpired() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());
        givenFileInStore(systemDeletedFile());

        final var existingFile = writableStore.get(fileId);
        assertThat(existingFile).isPresent();
        assertThat(existingFile.get().deleted()).isTrue();
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        lenient().when(handleContext.consensusNow()).thenReturn(instant);
        lenient().when(instant.getEpochSecond()).thenReturn(existingFile.get().expirationSecond() - 100);
        subject.handle(handleContext);

        final var changedFile = writableStore.get(fileId);

        assertThat(changedFile).isPresent();
        assertThat(changedFile.get().deleted()).isFalse();
        assertThat(changedFile.get().expirationSecond()).isEqualTo(PRE_SYSTEM_DELETE_EXPIRY);
        assertThat(changedFile.get().preSystemDeleteExpirationSecond()).isZero();
        assertThat(changedFile.get().contents()).isEqualTo(Bytes.wrap(contents));
        assertThat(changedFile.get().keys()).isEqualTo(keys);
        assertThat(changedFile.get().memo()).isEqualTo(memo);
    }

    @Test
    @DisplayName("Fails handle and leaves the file unchanged if the file was never deleted")
    void rejectsFileThatWasNeverDeleted() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());

        final var existingFile = writableStore.get(fileId);
        assertThat(existingFile).isPresent();
        assertThat(existingFile.get().deleted()).isFalse();
        assertThat(existingFile.get().preSystemDeleteExpirationSecond()).isZero();
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        lenient().when(handleContext.consensusNow()).thenReturn(instant);
        lenient().when(instant.getEpochSecond()).thenReturn(existingFile.get().expirationSecond() - 100);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .extracting(e -> ((HandleException) e).getStatus())
                .isEqualTo(INVALID_FILE_ID);
        assertThat(writableStore.get(fileId)).isEqualTo(existingFile);
        assertThat(writableStore.modifiedFiles()).isEmpty();
    }

    @Test
    @DisplayName("Fails handle and leaves the file deleted if the file was deleted by its owner")
    void rejectsFileDeletedByItsOwner() {
        given(handleContext.body()).willReturn(newFileUnDeleteTxn());
        // An owner delete marks the file deleted, clears its contents and records no pre-delete expiration time
        givenFileInStore(new File(fileId, expirationTime, keys, Bytes.EMPTY, memo, true, 0L));

        final var existingFile = writableStore.get(fileId);
        assertThat(existingFile).isPresent();
        assertThat(existingFile.get().deleted()).isTrue();
        given(storeFactory.writableStore(WritableFileStore.class)).willReturn(writableStore);

        lenient().when(handleContext.consensusNow()).thenReturn(instant);
        lenient().when(instant.getEpochSecond()).thenReturn(existingFile.get().expirationSecond() - 100);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .extracting(e -> ((HandleException) e).getStatus())
                .isEqualTo(INVALID_FILE_ID);
        assertThat(writableStore.get(fileId)).isEqualTo(existingFile);
        assertThat(writableStore.modifiedFiles()).isEmpty();
    }

    /**
     * Returns the file as a system delete leaves it: marked deleted, contents kept, and the expiration time it
     * had before the delete recorded.
     */
    private File systemDeletedFile() {
        return new File(fileId, expirationTime, keys, Bytes.wrap(contents), memo, true, PRE_SYSTEM_DELETE_EXPIRY);
    }

    private void givenFileInStore(final File fileInState) {
        file = fileInState;
        writableFileState = writableFileStateWithOneKey();
        given(writableStates.<FileID, File>get(FILES_STATE_ID)).willReturn(writableFileState);
        writableStore = new WritableFileStore(writableStates, writableEntityCounters);
    }

    private Key mockPayerLookup() throws PreCheckException {
        return FileTestUtils.mockPayerLookup(A_COMPLEX_KEY, payerId, accountStore);
    }

    private TransactionBody newSystemDeleteTxn() {
        final var txnId = TransactionID.newBuilder().accountID(payerId).build();
        final var deleteFileSystemBuilder =
                SystemUndeleteTransactionBody.newBuilder().fileID(WELL_KNOWN_SYSTEM_FILE_ID);
        return TransactionBody.newBuilder()
                .transactionID(txnId)
                .systemUndelete(deleteFileSystemBuilder.build())
                .build();
    }

    private TransactionBody newFileUnDeleteTxn() {
        final var txnId = TransactionID.newBuilder().accountID(payerId).build();
        final var deleteFileSystemBuilder =
                SystemUndeleteTransactionBody.newBuilder().fileID(WELL_KNOWN_FILE_ID);
        return TransactionBody.newBuilder()
                .transactionID(txnId)
                .systemUndelete(deleteFileSystemBuilder.build())
                .build();
    }
}
