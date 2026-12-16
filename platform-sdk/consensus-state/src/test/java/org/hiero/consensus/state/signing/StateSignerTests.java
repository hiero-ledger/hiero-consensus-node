// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.signing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import org.hiero.base.crypto.BytesSigner;
import org.hiero.base.crypto.test.fixtures.CryptoRandotron;
import org.hiero.consensus.crypto.PlatformSigner;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

public class StateSignerTests {

    @AfterEach
    void tearDown() {
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();
    }

    @Test
    void doNotSignPcesState() {
        final SignedState signedState =
                new RandomSignedStateGenerator().setPcesRound(true).build();

        final StateSigner stateSigner = new DefaultStateSigner(mock(BytesSigner.class));

        final ReservedSignedState reservedSignedState = signedState.reserve("test");
        final StateSignatureTransaction signatureTransaction = stateSigner.signState(reservedSignedState);
        assertTrue(reservedSignedState.isClosed());
        assertNull(signatureTransaction);
    }

    @Test
    void signRegularState() {
        final CryptoRandotron randotron = CryptoRandotron.create();

        final SignedState signedState =
                new RandomSignedStateGenerator().setPcesRound(false).build();

        final BytesSigner bytesSigner = mock(BytesSigner.class);
        final Bytes signature = randotron.nextSignatureBytes();
        when(bytesSigner.sign(any(Bytes.class))).thenReturn(signature);

        final StateSigner stateSigner = new DefaultStateSigner(bytesSigner);

        final ReservedSignedState reservedSignedState = signedState.reserve("test");
        final StateSignatureTransaction payload = stateSigner.signState(reservedSignedState);
        assertTrue(reservedSignedState.isClosed());
        assertNotNull(payload);
        assertEquals(payload.signature(), signature);
    }
}
