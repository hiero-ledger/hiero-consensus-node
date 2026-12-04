// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import com.hedera.pbj.runtime.ProtoArrayWriterTools;
import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;

/// Headers of the frames that [AsyncOutputStream] writes and [AsyncInputStream] reads.
///
/// Every message is preceded by a header: the message length plus one, as a protobuf unsigned varint. Reconnect
/// requests and most responses are shorter than 127 bytes, so their header is one byte. A header of zero ends the
/// stream. The length is shifted by one, so an empty message can still be sent.
public final class FrameHeader {

    /// What [#read(ReadableSequentialData)] returns for the end of stream header.
    public static final int END_OF_STREAM = -1;

    /// The longest header [#encode(byte[], int)] writes, enough for any message length.
    public static final int MAX_SIZE = 5;

    private FrameHeader() {}

    /// Encodes the header of a message of the given length.
    ///
    /// @param buffer        the buffer to encode the header to, at least [#MAX_SIZE] bytes long
    /// @param messageLength the message length
    /// @return the header size in bytes
    /// @throws IllegalArgumentException if the length is negative or [Integer#MAX_VALUE]
    public static int encode(@NonNull final byte[] buffer, final int messageLength) {
        if ((messageLength < 0) || (messageLength == Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("Wrong message length: " + messageLength);
        }
        return ProtoArrayWriterTools.writeUnsignedVarInt(buffer, 0, messageLength + 1L);
    }

    /// Writes the end of stream header.
    ///
    /// @param out the stream to write to
    /// @throws IOException if writing fails
    public static void writeEndOfStream(@NonNull final OutputStream out) throws IOException {
        out.write(0);
    }

    /// Reads a header. Like protobuf, it accepts a varint padded beyond [#MAX_SIZE] bytes, as long as the value
    /// is in range.
    ///
    /// @param in the data to read from
    /// @return the message length, or [#END_OF_STREAM] for the end of stream header
    /// @throws UncheckedIOException if reading fails, or wraps an [EOFException] if the data ends before the
    ///     header does
    /// @throws DataEncodingException if the header isn't a varint or encodes a value above [Integer#MAX_VALUE]
    public static int read(@NonNull final ReadableSequentialData in) {
        final long value;
        try {
            value = in.readVarLong(false);
        } catch (final BufferUnderflowException e) {
            // PBJ signals the end of the data with an unchecked exception that has no message
            final EOFException eof = new EOFException("Stream ended inside a frame header");
            eof.initCause(e);
            throw new UncheckedIOException(eof);
        }
        if ((value < 0) || (value > Integer.MAX_VALUE)) {
            throw new DataEncodingException("Frame header is out of range: " + Long.toUnsignedString(value));
        }
        return (int) value - 1;
    }
}
