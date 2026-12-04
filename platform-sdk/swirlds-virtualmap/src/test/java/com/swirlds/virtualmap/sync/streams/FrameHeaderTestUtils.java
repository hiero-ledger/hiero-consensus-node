// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import java.io.IOException;
import java.io.OutputStream;

/// Builds framed input for tests of [FrameHeader] and [AsyncInputStream].
final class FrameHeaderTestUtils {

    private FrameHeaderTestUtils() {}

    /// Writes the header of a message of the given length.
    ///
    /// @param out           the stream to write to
    /// @param messageLength the message length
    /// @throws IOException if writing fails
    static void writeHeader(final OutputStream out, final int messageLength) throws IOException {
        final byte[] buffer = new byte[FrameHeader.MAX_SIZE];
        out.write(buffer, 0, FrameHeader.encode(buffer, messageLength));
    }
}
