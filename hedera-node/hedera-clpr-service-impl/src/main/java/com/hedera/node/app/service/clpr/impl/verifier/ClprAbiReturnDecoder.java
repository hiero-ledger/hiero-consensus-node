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

/**
 * Checks the strict ABI layout before decoding verifier output. Each dynamic value must occupy the
 * next contiguous region of the return, so decoding work and allocation stay proportional to the
 * encoded size.
 */
final class ClprAbiReturnDecoder {
    private static final int WORD_BYTES = 32;

    private ClprAbiReturnDecoder() {}

    @NonNull
    static Tuple decode(@NonNull final TupleType<Tuple> type, @NonNull final Bytes rawReturn) {
        final var buffer = ByteBuffer.wrap(rawReturn.toByteArray());
        if (tupleEnd(type, buffer, 0) != buffer.limit()) {
            throw new IllegalArgumentException("Trailing bytes in verifier ABI return");
        }
        return type.decode(buffer);
    }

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
            final long paddedLength = (length + WORD_BYTES - 1L) & -WORD_BYTES;
            return checkedEnd(buffer, data, paddedLength);
        }

        final int elementHeadSize = headSize(element);
        if (elementHeadSize == 0 && length != 0) {
            throw new IllegalArgumentException("Nonempty array of zero-width verifier ABI values");
        }
        int tail = checkedEnd(buffer, data, (long) length * elementHeadSize);
        if (element.isDynamic()) {
            for (int head = data, i = 0; i < length; i++, head += elementHeadSize) {
                // Dynamic array element offsets are relative to the data after the length word.
                requireOffset(buffer, head, tail - data);
                tail = dynamicEnd(element, buffer, tail);
            }
        }
        return tail;
    }

    private static int tupleHeadSize(final TupleType<?> type) {
        int size = 0;
        for (int i = 0; i < type.size(); i++) {
            size = Math.addExact(size, headSize(type.get(i)));
        }
        return size;
    }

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

    private static void requireOffset(final ByteBuffer buffer, final int start, final int expectedOffset) {
        if (readSizeWord(buffer, start) != expectedOffset) {
            throw new IllegalArgumentException("Noncanonical offset in verifier ABI return");
        }
    }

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

    private static int checkedEnd(final ByteBuffer buffer, final int start, final long size) {
        if (size > buffer.limit() - start) {
            throw new IllegalArgumentException("Truncated verifier ABI return");
        }
        return start + (int) size;
    }
}
