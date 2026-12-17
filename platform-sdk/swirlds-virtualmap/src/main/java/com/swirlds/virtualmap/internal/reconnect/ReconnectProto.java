// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.hedera.pbj.runtime.FieldDefinition;
import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Protobuf helpers shared by {@link PullVirtualTreeRequest} and {@link PullVirtualTreeResponse}.
 *
 * <p>Both messages carry a {@link NodeGroup} as two fields: the first path and the mask. A single node has mask 1,
 * which isn't sent: a missing mask means 1.
 */
final class ReconnectProto {

    private ReconnectProto() {}

    /**
     * Returns the value of the mask field for a group: 0, which isn't sent, for a single node, or the group mask.
     *
     * @param group the group
     * @return the mask field value
     */
    static int maskField(@NonNull final NodeGroup group) {
        return (group.mask() == 1) ? 0 : group.mask();
    }

    /**
     * Creates a group from parsed fields. A missing mask is 1, see {@link #maskField(NodeGroup)}.
     *
     * @param firstPath the first path field, a uint64
     * @param mask the mask field
     * @return the group
     * @throws IllegalArgumentException if the fields aren't a valid group, or a path in the group is negative
     */
    @NonNull
    static NodeGroup group(final long firstPath, final int mask) {
        final NodeGroup group = new NodeGroup(firstPath, (mask == 0) ? 1 : mask);
        // A uint64 above Long.MAX_VALUE is parsed as a negative path
        if ((group.firstPath() < 0) || (group.lastPath() < 0)) {
            throw new IllegalArgumentException("Wrong group path: " + Long.toUnsignedString(firstPath));
        }
        return group;
    }

    /**
     * Checks that a parsed tag has the wire type of the given field.
     *
     * @param tag the parsed tag, with the field number and the wire type
     * @param field the field the tag number belongs to
     * @throws IllegalArgumentException if the wire type is wrong
     */
    static void checkWireType(final int tag, @NonNull final FieldDefinition field) {
        if ((tag & ProtoConstants.TAG_WIRE_TYPE_MASK)
                != ProtoWriterTools.wireType(field).ordinal()) {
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
