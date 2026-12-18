// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.swirlds.virtualmap.sync.LearnerTreeExchanger;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import java.util.concurrent.CountDownLatch;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * A task running on the learner side, which is responsible for sending requests to the teacher.
 *
 * <p>Before these tasks are started, the root node (path 0) request/response exchange is
 * performed synchronously by {@link com.swirlds.virtualmap.sync.LearningSynchronizer}, so the
 * traversal order is already fully initialized when this task begins.
 *
 * <p>This tasks terminates either on exception or when no node range is left to send (when null is returned by the exchanger).
 */
public class LearnerPullVirtualTreeSendTask implements Runnable {

    private static final Logger logger = LogManager.getLogger(LearnerPullVirtualTreeSendTask.class);

    private final AsyncOutputStream out;
    private final LearnerTreeExchanger treeExchanger;
    private final int hashPrefixLength;

    private final CountDownLatch tasksDone;

    /**
     * Create a thread for sending node requests to the teacher.
     *
     * @param out
     * 		the output stream, this object is responsible for closing this when finished
     * @param treeExchanger
     * 		the exchanger used to determine what to send to the teacher
     * @param hashPrefixLength
     *      the number of leading hash bytes to send in requests
     * @param tasksDone
     *      the counter to decrease when this task is finished
     */
    public LearnerPullVirtualTreeSendTask(
            final AsyncOutputStream out,
            final LearnerTreeExchanger treeExchanger,
            final int hashPrefixLength,
            final CountDownLatch tasksDone) {
        this.out = out;
        this.treeExchanger = treeExchanger;
        this.hashPrefixLength = hashPrefixLength;
        this.tasksDone = tasksDone;
    }

    /**
     * Main loop for the sender thread. Continuously queries the exchanger for the next node range to
     * request. Task finishes when all ranges are exhausted (null is returned).
     */
    @Override
    public void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                final NodeRange range = treeExchanger.getNextRangeToSend();
                if (range == null) {
                    break;
                }
                if (range == NodeRange.NOT_AVAILABLE_YET) {
                    // No range available to send yet. Slow down
                    Thread.sleep(0, 1);
                    continue;
                }
                sendRequest(new PullVirtualTreeRequest(range, treeExchanger.getNodeHashes(range), hashPrefixLength));
                treeExchanger.onRequestSend();
            }
        } catch (final InterruptedException ex) {
            logger.warn(RECONNECT.getMarker(), "Learner sending task is interrupted");
            Thread.currentThread().interrupt();
        } finally {
            tasksDone.countDown();
        }
    }

    /**
     * Serializes the given request to bytes and sends it through the async output stream.
     *
     * @param request the request to send
     * @throws InterruptedException if interrupted while waiting to enqueue
     */
    private void sendRequest(final PullVirtualTreeRequest request) throws InterruptedException {
        final byte[] bytes = new byte[request.getSizeInBytes()];
        request.writeTo(BufferedData.wrap(bytes));
        out.sendAsync(bytes);
    }
}
