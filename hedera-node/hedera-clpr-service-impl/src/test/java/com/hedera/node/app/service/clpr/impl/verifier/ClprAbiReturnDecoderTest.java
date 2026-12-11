// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.esaulpaugh.headlong.abi.Tuple;
import com.esaulpaugh.headlong.abi.TupleType;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import org.junit.jupiter.api.Test;

/** Tests the ABI layout checks that run before Headlong decodes verifier returns. */
class ClprAbiReturnDecoderTest {
    private static final int WORD_BYTES = 32;

    /** Verifies that each dynamic tuple member must have its own tail. */
    @Test
    void rejectsRepeatedTupleOffset() {
        final TupleType<Tuple> type = TupleType.parse("(bytes,bytes)");
        final var encoded = type.encode(Tuple.of(new byte[0], new byte[0]));
        final int firstOffset = encoded.getInt(WORD_BYTES - Integer.BYTES);
        encoded.putInt(2 * WORD_BYTES - Integer.BYTES, firstOffset);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Noncanonical offset");
    }

    /** Verifies that each dynamic array element must have its own tail. */
    @Test
    void rejectsRepeatedArrayElementOffset() {
        final TupleType<Tuple> type = TupleType.parse("(bytes[])");
        final var encoded = type.encode(Tuple.singleton(new byte[][] {new byte[0], new byte[0]}));
        final int arrayStart = encoded.getInt(WORD_BYTES - Integer.BYTES);
        final int firstOffsetPosition = arrayStart + 2 * WORD_BYTES - Integer.BYTES;
        final int firstOffset = encoded.getInt(firstOffsetPosition);
        encoded.putInt(firstOffsetPosition + WORD_BYTES, firstOffset);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Noncanonical offset");
    }

    /** Verifies that fixed-length array offsets are relative to the first element head. */
    @Test
    void acceptsCanonicalFixedArrayOfDynamicValues() {
        final TupleType<Tuple> type = TupleType.parse("(bytes[2])");
        final var value = Tuple.singleton(new byte[][] {new byte[] {1}, new byte[] {2, 3}});

        assertThat(ClprAbiReturnDecoder.decode(
                        type, Bytes.wrap(type.encode(value).array())))
                .isEqualTo(value);
    }

    /** Verifies that a nonempty array must occupy space for each element. */
    @Test
    void rejectsNonemptyArrayOfZeroWidthValues() {
        final TupleType<Tuple> type = TupleType.parse("(()[])");
        final var encoded = type.encode(Tuple.singleton(new Tuple[] {Tuple.EMPTY}));

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("zero-width");
    }
}
