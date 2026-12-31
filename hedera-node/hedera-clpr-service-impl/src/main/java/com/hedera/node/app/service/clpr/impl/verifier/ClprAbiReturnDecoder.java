// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static com.esaulpaugh.headlong.abi.ABIType.TYPE_CODE_BYTE;
import static com.esaulpaugh.headlong.abi.ArrayType.DYNAMIC_LENGTH;

import com.esaulpaugh.headlong.abi.ABIType;
import com.esaulpaugh.headlong.abi.ArrayType;
import com.esaulpaugh.headlong.abi.Tuple;
import com.esaulpaugh.headlong.abi.TupleType;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Checks the strict ABI layout before decoding verifier output. Each dynamic value must occupy the
 * next contiguous region of the return, so decoding work and allocation stay proportional to the
 * encoded size. Nonempty arrays of zero-width values are rejected because their element count
 * can grow without increasing the encoded size.
 *
 * <p>Strings must be well-formed UTF-8. Headlong would replace malformed bytes with U+FFFD, so
 * different returns could decode to the same value. Headlong then decodes the values.
 */
final class ClprAbiReturnDecoder {
    private static final int WORD_BYTES = 32;

    /** Prevents instantiation of the verifier return decoder. */
    private ClprAbiReturnDecoder() {}

    /**
     * Validates the layout of a verifier return before decoding it with Headlong.
     *
     * @param type the tuple schema for the verifier return
     * @param rawReturn the bytes returned by the verifier
     * @return the decoded return tuple
     * @throws IllegalArgumentException if the return has an invalid ABI layout or value
     */
    @NonNull
    static Tuple decode(@NonNull final TupleType<Tuple> type, @NonNull final Bytes rawReturn) {
        final var buffer = ByteBuffer.wrap(rawReturn.toByteArray());
        if (tupleEnd(type, buffer, 0) != buffer.limit()) {
            throw new IllegalArgumentException("Trailing bytes in verifier ABI return");
        }
        return type.decode(buffer);
    }

    /**
     * Checks that a tuple's head fits and that its dynamic values are contiguous and in order.
     *
     * @param type the tuple schema
     * @param buffer the encoded verifier return
     * @param start the absolute offset of the tuple head
     * @return the absolute offset immediately after the tuple
     * @throws IllegalArgumentException if the tuple layout is invalid or truncated
     */
    private static int tupleEnd(final TupleType<?> type, final ByteBuffer buffer, final int start) {
        int head = start;
        int tail = checkedEnd(buffer, start, tupleHeadSize(type));
        for (int i = 0; i < type.size(); i++) {
            final ABIType<?> element = type.get(i);
            if (element.isDynamic()) {
                requireOffset(buffer, head, tail - start);
                tail = dynamicEnd(element, buffer, tail);
            }
            head += headSize(element);
        }
        return tail;
    }

    /**
     * Checks the encoded bounds of a dynamic tuple, array, byte string, or string.
     *
     * @param type the schema of the dynamic value
     * @param buffer the encoded verifier return
     * @param start the absolute offset of the dynamic value
     * @return the absolute offset immediately after the value, including padding
     * @throws IllegalArgumentException if the value layout is invalid or truncated
     */
    private static int dynamicEnd(final ABIType<?> type, final ByteBuffer buffer, final int start) {
        if (type instanceof TupleType<?> tuple) {
            return tupleEnd(tuple, buffer, start);
        }

        final var array = type.asArrayType();
        final boolean hasLengthWord = array.getLength() == DYNAMIC_LENGTH;
        final int length = hasLengthWord ? readSizeWord(buffer, start) : array.getLength();
        final int data = hasLengthWord ? start + WORD_BYTES : start;
        final var element = array.getElementType();
        if (element.typeCode() == TYPE_CODE_BYTE) {
            // Headlong represents ABI bytes and string as arrays of bytes.
            // Widen before adding, so a length near Integer.MAX_VALUE cannot overflow to a negative size
            final long paddedLength = ((long) length + WORD_BYTES - 1) & -WORD_BYTES;
            final int end = checkedEnd(buffer, data, paddedLength);
            if (array.isString()) {
                requireUtf8(buffer, data, length);
            }
            return end;
        }

        final int elementHeadSize = headSize(element);
        if (elementHeadSize == 0 && length != 0) {
            throw new IllegalArgumentException("Nonempty array of zero-width verifier ABI values");
        }
        int tail = checkedEnd(buffer, data, (long) length * elementHeadSize);
        if (element.isDynamic()) {
            for (int head = data, i = 0; i < length; i++, head += elementHeadSize) {
                // Array element offsets are relative to the first element head.
                requireOffset(buffer, head, tail - data);
                tail = dynamicEnd(element, buffer, tail);
            }
        }
        return tail;
    }

    /**
     * Computes the size of a tuple head, including inline static values and dynamic offset words.
     *
     * @param type the tuple schema
     * @return the number of bytes occupied by the tuple head
     */
    private static int tupleHeadSize(final TupleType<?> type) {
        int size = 0;
        for (int i = 0; i < type.size(); i++) {
            size = Math.addExact(size, headSize(type.get(i)));
        }
        return size;
    }

    /**
     * Computes the width of a value in its parent's head. Dynamic values occupy one offset word.
     *
     * @param type the schema of the value
     * @return the number of bytes the value occupies in the head
     */
    private static int headSize(final ABIType<?> type) {
        if (!type.isDynamic()) {
            if (type instanceof TupleType<?> tuple) {
                return tupleHeadSize(tuple);
            }
            if (type instanceof ArrayType<?, ?, ?> array
                    && array.getElementType().typeCode() != TYPE_CODE_BYTE) {
                return Math.multiplyExact(array.getLength(), headSize(array.getElementType()));
            }
        }
        return WORD_BYTES;
    }

    /**
     * Checks that a dynamic offset points to the next available byte in its container's tail.
     *
     * @param buffer the encoded verifier return
     * @param start the absolute position of the offset word
     * @param expectedOffset the next tail position relative to the container's offset base
     * @throws IllegalArgumentException if the offset word is missing, invalid, or noncanonical
     */
    private static void requireOffset(final ByteBuffer buffer, final int start, final int expectedOffset) {
        if (readSizeWord(buffer, start) != expectedOffset) {
            throw new IllegalArgumentException("Noncanonical offset in verifier ABI return");
        }
    }

    /**
     * Checks that a string value is well-formed UTF-8.
     *
     * @param buffer the encoded verifier return
     * @param start the absolute offset of the string's bytes
     * @param length the number of bytes in the string, already checked to fit in the buffer
     * @throws IllegalArgumentException if the bytes are not well-formed UTF-8
     */
    private static void requireUtf8(final ByteBuffer buffer, final int start, final int length) {
        try {
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(buffer.slice(start, length));
        } catch (final CharacterCodingException e) {
            throw new IllegalArgumentException("Malformed UTF-8 string in verifier ABI return", e);
        }
    }

    /**
     * Reads an unsigned ABI length or offset that fits in a Java buffer index.
     *
     * @param buffer the encoded verifier return
     * @param start the absolute position of the word
     * @return the nonnegative value of the word
     * @throws IllegalArgumentException if the word is truncated or exceeds the index range
     */
    private static int readSizeWord(final ByteBuffer buffer, final int start) {
        checkedEnd(buffer, start, WORD_BYTES);
        final long size = buffer.getLong(start + 3 * Long.BYTES);
        if (size < 0
                || size > Integer.MAX_VALUE
                || buffer.getLong(start) != 0
                || buffer.getLong(start + Long.BYTES) != 0
                || buffer.getLong(start + 2 * Long.BYTES) != 0) {
            throw new IllegalArgumentException("Invalid size or offset in verifier ABI return");
        }
        return (int) size;
    }

    /**
     * Computes a region's end after checking that its full length fits in the buffer.
     *
     * @param buffer the encoded verifier return
     * @param start the absolute offset of the region
     * @param size the nonnegative length of the region in bytes
     * @return the absolute offset immediately after the region
     * @throws IllegalArgumentException if the region extends beyond the buffer limit
     */
    private static int checkedEnd(final ByteBuffer buffer, final int start, final long size) {
        if (size > buffer.limit() - start) {
            throw new IllegalArgumentException("Truncated verifier ABI return");
        }
        return start + (int) size;
    }
}
