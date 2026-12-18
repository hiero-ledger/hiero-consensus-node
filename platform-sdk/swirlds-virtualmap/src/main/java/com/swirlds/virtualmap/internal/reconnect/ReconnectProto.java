// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.hedera.pbj.runtime.FieldDefinition;
import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;

/**
 * Protobuf helpers shared by {@link PullVirtualTreeRequest} and {@link PullVirtualTreeResponse}.
 *
 * <p>Both messages carry the paths of the requested nodes in two fields: the first path as a {@code uint64}, and
 * the other paths as a packed {@code repeated sint64}, each as the difference from the previous path. Nodes
 * requested together are usually next to each other, so a difference takes a byte.
 */
final class ReconnectProto {

    private ReconnectProto() {}

    /**
     * Checks the paths of a request or a response.
     *
     * @param paths the paths
     * @throws IllegalArgumentException if there are no paths, more than {@link PullVirtualTreeRequest#MAX_PATHS}, or a negative one
     */
    static void checkPaths(@NonNull final long[] paths) {
        if ((paths.length == 0) || (paths.length > PullVirtualTreeRequest.MAX_PATHS)) {
            throw new IllegalArgumentException("Wrong number of paths: " + paths.length);
        }
        for (final long path : paths) {
            if (path < 0) {
                throw new IllegalArgumentException("Negative path: " + path);
            }
        }
    }

    /**
     * Returns the size of the two path fields.
     *
     * @param pathField the field of the first path
     * @param deltasField the field of the other paths
     * @param paths the paths
     * @return the size in bytes
     */
    static int sizeOfPaths(
            @NonNull final FieldDefinition pathField,
            @NonNull final FieldDefinition deltasField,
            @NonNull final long[] paths) {
        int size = ProtoWriterTools.sizeOfLong(pathField, paths[0]);
        if (paths.length > 1) {
            size += ProtoWriterTools.sizeOfDelimited(deltasField, sizeOfDeltas(paths));
        }
        return size;
    }

    /**
     * Writes the two path fields. The second field isn't written for a single path.
     *
     * @param out the data to write to
     * @param pathField the field of the first path
     * @param deltasField the field of the other paths
     * @param paths the paths
     */
    static void writePaths(
            @NonNull final WritableSequentialData out,
            @NonNull final FieldDefinition pathField,
            @NonNull final FieldDefinition deltasField,
            @NonNull final long[] paths) {
        ProtoWriterTools.writeLong(out, pathField, paths[0]);
        if (paths.length > 1) {
            ProtoWriterTools.writeTag(out, deltasField, ProtoConstants.WIRE_TYPE_DELIMITED);
            out.writeVarInt(sizeOfDeltas(paths), false);
            for (int i = 1; i < paths.length; i++) {
                out.writeVarLong(paths[i] - paths[i - 1], true);
            }
        }
    }

    private static int sizeOfDeltas(final long[] paths) {
        int size = 0;
        for (int i = 1; i < paths.length; i++) {
            final long delta = paths[i] - paths[i - 1];
            // The size of the zigzag encoding
            size += ProtoWriterTools.sizeOfVarInt64((delta << 1) ^ (delta >> 63));
        }
        return size;
    }

    /**
     * Reads the differences between paths, the value of the second path field.
     *
     * @param in the data, positioned after the field tag
     * @param field the field, for error messages
     * @return the differences
     * @throws IllegalArgumentException if the field is longer than the rest of the data, or has more than
     *     {@code MAX_PATHS - 1} differences
     */
    @NonNull
    static long[] readDeltas(@NonNull final ReadableSequentialData in, @NonNull final FieldDefinition field) {
        final int length = readLength(in, field);
        final long limit = in.limit();
        in.limit(in.position() + length);
        // A difference takes at least a byte
        final long[] deltas = new long[Math.min(length, PullVirtualTreeRequest.MAX_PATHS - 1)];
        int count = 0;
        while (in.hasRemaining()) {
            if (count == deltas.length) {
                throw new IllegalArgumentException("Too many paths in " + field.name());
            }
            deltas[count++] = in.readVarLong(true);
        }
        in.limit(limit);
        return (count == deltas.length) ? deltas : Arrays.copyOf(deltas, count);
    }

    /**
     * Returns the paths given by the two path fields.
     *
     * @param path the first path
     * @param deltas the differences between paths, see {@link #readDeltas(ReadableSequentialData, FieldDefinition)}
     * @return the paths
     * @throws IllegalArgumentException if a path is negative or doesn't fit in a long
     */
    @NonNull
    static long[] paths(final long path, @NonNull final long[] deltas) {
        final long[] paths = new long[deltas.length + 1];
        paths[0] = path;
        try {
            for (int i = 0; i < deltas.length; i++) {
                paths[i + 1] = Math.addExact(paths[i], deltas[i]);
            }
        } catch (final ArithmeticException e) {
            throw new IllegalArgumentException("Path out of range", e);
        }
        checkPaths(paths);
        return paths;
    }

    /**
     * Checks that a parsed tag has the wire type of the given field. Repeated fields are packed or messages, so their
     * wire type is delimited.
     *
     * @param tag the parsed tag, with the field number and the wire type
     * @param field the field the tag number belongs to
     * @throws IllegalArgumentException if the wire type is wrong
     */
    static void checkWireType(final int tag, @NonNull final FieldDefinition field) {
        final ProtoConstants wireType =
                field.repeated() ? ProtoConstants.WIRE_TYPE_DELIMITED : ProtoWriterTools.wireType(field);
        if ((tag & ProtoConstants.TAG_WIRE_TYPE_MASK) != wireType.ordinal()) {
            throw new IllegalArgumentException("Wrong wire type for " + field.name() + " field: " + tag);
        }
    }

    /**
     * Reads the length of a delimited field, and checks that the field fits in the rest of the data.
     *
     * @param in the data, positioned after the field tag
     * @param field the field, for the error message
     * @return the field length
     * @throws IllegalArgumentException if the length is negative or longer than the rest of the data
     */
    static int readLength(@NonNull final ReadableSequentialData in, @NonNull final FieldDefinition field) {
        final long length = in.readVarLong(false);
        if ((length < 0) || (length > in.remaining())) {
            throw new IllegalArgumentException("Wrong " + field.name() + " length: " + length);
        }
        return (int) length;
    }

    /**
     * Reads the bytes of a delimited field.
     *
     * @param in the data, positioned after the field tag
     * @param field the field, for the error message
     * @return the field bytes
     * @throws IllegalArgumentException if the length is negative or longer than the rest of the data
     */
    @NonNull
    static Bytes readDelimited(@NonNull final ReadableSequentialData in, @NonNull final FieldDefinition field) {
        return in.readBytes(readLength(in, field));
    }

    /**
     * Writes a delimited field: the tag, the length, then the bytes. Written even if the bytes are empty.
     *
     * @param out the data to write to
     * @param field the field
     * @param bytes the field bytes
     */
    static void writeDelimited(
            @NonNull final WritableSequentialData out,
            @NonNull final FieldDefinition field,
            @NonNull final Bytes bytes) {
        ProtoWriterTools.writeTag(out, field);
        out.writeVarInt(Math.toIntExact(bytes.length()), false);
        out.writeBytes(bytes);
    }
}
