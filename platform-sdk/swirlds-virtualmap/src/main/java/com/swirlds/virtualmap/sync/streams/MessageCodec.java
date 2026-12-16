// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import edu.umd.cs.findbugs.annotations.NonNull;

/// Base for the [Codec]s of hand-written messages sent through [AsyncOutputStream] and [AsyncInputStream].
/// Subclasses implement [#parseMessage(ReadableSequentialData)],
/// [#writeImpl(Object, com.hedera.pbj.runtime.io.WritableSequentialData)] and [#measureRecord(Object)], the only
/// methods the streams need. The other [Codec] methods throw [UnsupportedOperationException].
///
/// @param <T> the message type
public abstract class MessageCodec<T> extends Codec<T> {

    /// Parses a message that takes all of the input. [AsyncInputStream] reuses the input buffer for the next
    /// message, so the message must copy any bytes it keeps.
    ///
    /// @param input the message
    /// @return the parsed message
    /// @throws ParseException if the message is malformed
    @NonNull
    protected abstract T parseMessage(@NonNull ReadableSequentialData input) throws ParseException;

    /// Ignores the options: [AsyncInputStream] limits the message size, and messages don't nest.
    @NonNull
    @Override
    protected final T parseImpl(
            @NonNull final ReadableSequentialData input,
            final boolean strictMode,
            final boolean parseUnknownFields,
            final int maxDepth,
            final int maxSize)
            throws ParseException {
        return parseMessage(input);
    }

    @Override
    protected final long writeImpl(@NonNull final T item, @NonNull final RandomAccessData output, final long offset) {
        throw new UnsupportedOperationException("Not used by the async streams");
    }

    @Override
    public final T getDefaultInstance() {
        throw new UnsupportedOperationException("Not used by the async streams");
    }
}
