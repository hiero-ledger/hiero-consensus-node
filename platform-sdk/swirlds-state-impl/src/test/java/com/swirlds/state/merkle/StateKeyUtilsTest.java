// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle;

import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class StateKeyUtilsTest {

    @ParameterizedTest
    @ValueSource(ints = {2, 16, 127, 128, 65535, 65536})
    void testSingletonKeyBytes(final int stateId) {
        final Bytes keyBytes = StateKeyUtils.singletonKey(stateId);
        final ReadableSequentialData in = keyBytes.toReadableSequentialData();
        final int tag = in.readVarInt(false);
        Assertions.assertEquals(
                (StateKeyUtils.FIELD_NUM_SINGLETON << ProtoParserTools.TAG_FIELD_OFFSET)
                        | ProtoConstants.WIRE_TYPE_VARINT_OR_ZIGZAG.ordinal(),
                tag);
        final int sid = in.readVarInt(false);
        Assertions.assertEquals(stateId, sid);
        Assertions.assertFalse(in.hasRemaining());
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 11, 1023, 1024})
    void testQueueKeyBytes(final int stateId) {
        final Bytes keyBytes = StateKeyUtils.queueKey(stateId, stateId + 100);
        final ReadableSequentialData in = keyBytes.toReadableSequentialData();
        final int tag = in.readVarInt(false);
        Assertions.assertEquals(
                (stateId << ProtoParserTools.TAG_FIELD_OFFSET) | ProtoConstants.WIRE_TYPE_VARINT_OR_ZIGZAG.ordinal(),
                tag);
        final int ind = in.readVarInt(false);
        Assertions.assertEquals(stateId + 100, ind);
        Assertions.assertFalse(in.hasRemaining());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 15, 128, 10001})
    void testKVKeyBytes(final int stateId) {
        final Bytes key = Bytes.wrap("key123");
        final Bytes keyBytes = StateKeyUtils.kvKey(stateId, key);
        final ReadableSequentialData in = keyBytes.toReadableSequentialData();
        final int tag = in.readVarInt(false);
        Assertions.assertEquals(
                (stateId << ProtoParserTools.TAG_FIELD_OFFSET) | ProtoConstants.WIRE_TYPE_DELIMITED.ordinal(), tag);
        final int length = in.readVarInt(false);
        Assertions.assertEquals(key.length(), length);
        final Bytes bb = in.readBytes(length);
        Assertions.assertEquals(key, bb);
        Assertions.assertFalse(in.hasRemaining());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 15, 128, 10001})
    void testKVKeyBytesWithCodec(final int stateId) {
        final Bytes raw = Bytes.wrap("1234");
        final ProtoBytes key = new ProtoBytes(raw);
        final Bytes keyBytes = StateKeyUtils.kvKey(stateId, key, ProtoBytes.PROTOBUF);
        final ReadableSequentialData in = keyBytes.toReadableSequentialData();
        final int tag = in.readVarInt(false);
        Assertions.assertEquals(
                (stateId << ProtoParserTools.TAG_FIELD_OFFSET) | ProtoConstants.WIRE_TYPE_DELIMITED.ordinal(), tag);
        final int length = in.readVarInt(false);
        Assertions.assertEquals(key.protobufSize(), length);
        final Bytes bb = in.readBytes(length);
        Assertions.assertEquals(ProtoBytes.PROTOBUF.toBytes(key), bb);
        Assertions.assertFalse(in.hasRemaining());
    }
}
