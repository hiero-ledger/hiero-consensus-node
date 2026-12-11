// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.concurrent;

import com.swirlds.base.context.Context;
import com.swirlds.logging.api.Logger;
import com.swirlds.logging.api.Loggers;
import com.swirlds.logging.test.fixtures.LoggingMirror;
import com.swirlds.logging.test.fixtures.WithLoggingMirror;
import java.lang.Thread.UncaughtExceptionHandler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.hiero.base.concurrent.internal.DefaultExecutorFactory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

@WithLoggingMirror
public class ExecutorFactoryTest {

    private static final Logger log = Loggers.getLogger(ExecutorFactoryTest.class);

    @Test
    void test(LoggingMirror mirror) {
        // given
        final String platformId = "platform-123";
        final CountDownLatch latch = new CountDownLatch(3);
        // the handler counts down only after it has logged, so the latch opens when all three events exist
        final ExecutorFactory factory = getFactoryForPlatform(platformId, latch::countDown);

        // when
        final ExecutorService executor = factory.createExecutorService(4);
        executor.execute(() -> {
            log.info("message 1");
            latch.countDown();
        });
        executor.execute(() -> {
            throw new RuntimeException("This is a sample exception");
        });

        factory.createThread(() -> {
                    log.info("message 2");
                    latch.countDown();
                })
                .start();

        // then
        try {
            Assertions.assertTrue(latch.await(3, TimeUnit.SECONDS), "Not all tasks finished in time");
        } catch (InterruptedException e) {
            Assertions.fail("Interrupted while waiting for latch", e);
        }

        Assertions.assertEquals(3, mirror.getEventCount());
        Assertions.assertEquals(
                1,
                mirror.filter(event -> event.message().getMessage().equals("message 1"))
                        .getEventCount());
        Assertions.assertEquals(
                1,
                mirror.filter(event -> event.message().getMessage().equals("message 2"))
                        .getEventCount());
        Assertions.assertEquals(
                1, mirror.filter(event -> event.throwable() != null).getEventCount());
        Assertions.assertEquals(
                3,
                mirror.filter(event -> event.context().containsKey("platformId"))
                        .getEventCount());
        Assertions.assertEquals(
                3,
                mirror.filter(event -> event.context().get("platformId").equals("platform-123"))
                        .getEventCount());
    }

    public static ExecutorFactory getFactoryForPlatform(
            final String platformId, final Runnable afterUncaughtException) {
        final String groupName = "platform-group";
        final Runnable onStartup = () -> {
            Context.getThreadLocalContext().add("platformId", platformId);
        };
        final UncaughtExceptionHandler handler = (t, e) -> {
            log.withContext("platformId", platformId).error("Uncaught exception in thread: " + t.getName(), e);
            afterUncaughtException.run();
        };
        return DefaultExecutorFactory.create(groupName, onStartup, handler);
    }
}
