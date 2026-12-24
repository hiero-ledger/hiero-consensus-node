// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.swirlds.virtualmap.RecordAccessor;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import com.swirlds.virtualmap.sync.streams.AsyncInputStream;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import com.swirlds.virtualmap.sync.streams.YieldStrategy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.crypto.Hash;

/**
 * A task running on the teacher side, which is responsible for processing requests from the
 * learner. For every request, a response is sent to the provided async output stream. Async
 * streams serialize objects to the underlying output streams in a separate thread. This is
 * where the hash prefix provided by the learner is compared with the corresponding hash on the
 * teacher.
 *
 * <p>This task terminates either on exception or when no messages are returned by {@link AsyncInputStream}.
 */
public class TeacherPullVirtualTreeReceiveTask implements Runnable {

    private static final Logger logger = LogManager.getLogger(TeacherPullVirtualTreeReceiveTask.class);

    private final AsyncInputStream in;
    private final AsyncOutputStream out;
    private final RecordAccessor teacherView;
    private final CountDownLatch tasksDone;

    /**
     * Create new thread that will send data lessons and queries for a subtree.
     *
     * @param in                    the input stream
     * @param out                   the output stream
     * @param teacherView           view of teacher state
     */
    public TeacherPullVirtualTreeReceiveTask(
            final AsyncInputStream in,
            final AsyncOutputStream out,
            final RecordAccessor teacherView,
            final CountDownLatch tasksDone) {
        this.in = in;
        this.out = out;
        this.teacherView = teacherView;
        this.tasksDone = tasksDone;
    }

    /**
     * This thread is responsible for sending lessons (and nested queries) to the learner.
     */
    @Override
    public void run() {
        try {
            long requestCounter = 0;
            final long start = System.currentTimeMillis();
            while (!Thread.currentThread().isInterrupted()) {
                final byte[] requestBytes = in.readOrWait(YieldStrategy.BACK_OFF);
                if (requestBytes == null) {
                    break;
                }
                final PullVirtualTreeRequest request =
                        PullVirtualTreeRequest.parseFrom(BufferedData.wrap(requestBytes));
                requestCounter++;
                out.sendAsync(serializeMessage(createResponse(request)));
            }
            final long end = System.currentTimeMillis();
            final double requestRate = (end == start) ? 0.0 : (double) requestCounter / (end - start);
            logger.info(
                    RECONNECT.getMarker(),
                    "Teacher task: duration={}ms, requests={}, rate={}",
                    end - start,
                    requestCounter,
                    requestRate);
        } catch (final InterruptedException ex) {
            logger.warn(RECONNECT.getMarker(), "Teacher task is interrupted");
            Thread.currentThread().interrupt();
        } finally {
            tasksDone.countDown();
        }
    }

    /**
     * Creates the response to a request: compares the learner's hash prefix of every node in the range with the
     * teacher's hash, and loads the data of every dirty leaf.
     *
     * @param request the request from the learner
     * @return the response for the same range
     * @throws MerkleSynchronizationException if a node doesn't exist on the teacher, or the range has both dirty
     *     leaves and dirty internal nodes
     */
    private PullVirtualTreeResponse createResponse(final PullVirtualTreeRequest request) {
        final NodeRange range = request.range();
        int dirtyMask = 0;
        final List<VirtualLeafBytes<?>> leaves = new ArrayList<>(0);
        // The range's nodes are usually in one hash chunk, which is loaded once for all of them
        final Hash[] teacherHashes = teacherView.findHashes(range.firstPath(), range.count());
        for (int i = 0; i < range.count(); i++) {
            final long path = range.firstPath() + i;
            final Hash teacherHash = teacherHashes[i];
            // The only valid scenario, when teacherHash may be null, is the empty tree
            if ((teacherHash == null) && (path != 0)) {
                throw new MerkleSynchronizationException(
                        "Cannot load node hash (bad request from learner?), path=" + path);
            }
            if ((teacherHash != null) && !request.matches(i, teacherHash)) {
                dirtyMask |= 1 << i;
                if (teacherView.isLeaf(path)) {
                    leaves.add(teacherView.findLeafRecord(path));
                }
            }
        }
        if (!leaves.isEmpty() && (leaves.size() != Integer.bitCount(dirtyMask))) {
            throw new MerkleSynchronizationException("Request for both leaves and internal nodes: " + range);
        }
        return new PullVirtualTreeResponse(range, dirtyMask, 0, 0, leaves);
    }

    /**
     * Serializes the given response into a byte array suitable for sending via the async
     * output stream.
     *
     * @param response the response to serialize
     * @return the serialized bytes
     */
    private static byte[] serializeMessage(final PullVirtualTreeResponse response) {
        final byte[] bytes = new byte[response.getSizeInBytes()];
        response.writeTo(BufferedData.wrap(bytes));
        return bytes;
    }
}
