// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.stream.WritableStreamingData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import org.junit.jupiter.api.Test;

class StateKeyUtilsTest {

    // The original stream-based encoding, kept as the reference the optimized kvKey must match
    private static Bytes referenceKvKey(final int stateId, final Bytes key) throws IOException {
        final var bout = new ByteArrayOutputStream();
        final var out = new WritableStreamingData(bout);
        out.writeVarInt(
                (stateId << ProtoParserTools.TAG_FIELD_OFFSET) | ProtoConstants.WIRE_TYPE_DELIMITED.ordinal(), false);
        out.writeVarInt((int) key.length(), false);
        out.writeBytes(key);
        return Bytes.wrap(bout.toByteArray());
    }

    @Test
    void kvKeyMatchesReferenceEncodingAcrossVarintBoundaries() throws IOException {
        final var random = new Random(42);
        // State IDs straddle the 1/2/3-byte tag boundaries; key lengths straddle the 1/2/3-byte length boundaries
        for (final int stateId : new int[] {1, 15, 16, 2047, 2048, 262143, 262144}) {
            for (final int len : new int[] {0, 1, 127, 128, 16383, 16384, 20000}) {
                final byte[] raw = new byte[len];
                random.nextBytes(raw);
                final var key = Bytes.wrap(raw);
                assertThat(StateKeyUtils.kvKey(stateId, key)).isEqualTo(referenceKvKey(stateId, key));
            }
        }
    }
}
