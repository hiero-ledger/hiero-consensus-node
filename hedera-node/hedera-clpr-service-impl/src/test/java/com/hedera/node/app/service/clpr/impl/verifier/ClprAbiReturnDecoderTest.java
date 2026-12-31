// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.esaulpaugh.headlong.abi.Tuple;
import com.esaulpaugh.headlong.abi.TupleType;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

    /** Verifies that a dynamic tuple member cannot skip ahead past bytes no value occupies. */
    @Test
    void rejectsForwardTupleOffset() {
        final TupleType<Tuple> type = TupleType.parse("(bytes,bytes)");
        final var encoded = type.encode(Tuple.of(new byte[0], new byte[0]));
        final int secondOffset = encoded.getInt(2 * WORD_BYTES - Integer.BYTES);
        encoded.putInt(WORD_BYTES - Integer.BYTES, secondOffset);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Noncanonical offset");
    }

    /**
     * Verifies that an offset or length word with any nonzero byte above its low four bytes is rejected, rather than
     * read as the value of its low bytes.
     */
    @ParameterizedTest
    @CsvSource({"0,0", "0,8", "0,16", "0,24", "32,0", "32,8", "32,16", "32,24"})
    void rejectsSizeWordWithNonzeroHighBytes(final int word, final int highByte) {
        final TupleType<Tuple> type = TupleType.parse("(bytes)");
        // The offset word is at 0 and the length word at 32
        final var encoded = type.encode(Tuple.singleton(new byte[0]));
        encoded.put(word + highByte, (byte) 1);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid size or offset");
    }

    /** Verifies that a length of 2^31, past the largest Java buffer index, is rejected. */
    @Test
    void rejectsLengthPastTheLargestBufferIndex() {
        final TupleType<Tuple> type = TupleType.parse("(bytes)");
        final var encoded = type.encode(Tuple.singleton(new byte[0]));
        encoded.putLong(WORD_BYTES + 3 * Long.BYTES, Integer.MAX_VALUE + 1L);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid size or offset");
    }

    /** Verifies that a length of 2^31 - 1, a valid index but far past the return, is rejected before decoding. */
    @Test
    void rejectsLengthPastTheEndOfTheReturn() {
        final TupleType<Tuple> type = TupleType.parse("(bytes)");
        final var encoded = type.encode(Tuple.singleton(new byte[0]));
        encoded.putLong(WORD_BYTES + 3 * Long.BYTES, Integer.MAX_VALUE);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");
    }

    /** Verifies that a value with its padding exactly fills the return, and one byte less is rejected. */
    @Test
    void acceptsAnExactFitAndRejectsOneByteShort() {
        final TupleType<Tuple> type = TupleType.parse("(bytes)");
        // 31 bytes pad to one word, so the last byte of the return is padding
        final var value = Tuple.singleton(new byte[WORD_BYTES - 1]);
        final byte[] encoded = type.encode(value).array();

        assertThat(ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded))).isEqualTo(value);
        assertThatThrownBy(
                        () -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(Arrays.copyOf(encoded, encoded.length - 1))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");
    }

    /** Verifies that a well-formed multibyte UTF-8 string decodes unchanged. */
    @Test
    void acceptsWellFormedUtf8String() {
        final TupleType<Tuple> type = TupleType.parse("(string)");
        final var value = Tuple.singleton("hiero:\u00e9\u4e16");

        assertThat(ClprAbiReturnDecoder.decode(
                        type, Bytes.wrap(type.encode(value).array())))
                .isEqualTo(value);
    }

    /** Verifies that malformed UTF-8 in a string is rejected rather than replaced with U+FFFD. */
    @Test
    void rejectsMalformedUtf8String() {
        final TupleType<Tuple> type = TupleType.parse("(string)");
        final var encoded = type.encode(Tuple.singleton("ab"));
        // The string's bytes start after the offset and length words; 0xFF never appears in UTF-8
        encoded.put(2 * WORD_BYTES, (byte) 0xFF);

        assertThatThrownBy(() -> ClprAbiReturnDecoder.decode(type, Bytes.wrap(encoded.array())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed UTF-8");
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
