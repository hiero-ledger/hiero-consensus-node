// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import java.util.concurrent.locks.LockSupport;
import org.hiero.base.concurrent.SpinThenParkBackoff;

/**
 * Strategy to be used to yield the current thread while waiting for some data or resource.
 *
 * <ul>
 *   <li>{@link #SPIN} — calls {@link Thread#onSpinWait()}, yielding a CPU hint without relinquishing
 *       the OS thread. Lowest latency, highest CPU burn.</li>
 *   <li>{@link #PARK} — calls {@link LockSupport#parkNanos(long) LockSupport.parkNanos(1)},
 *       briefly suspending the thread. On Linux, it returns after tens of microseconds, so a thread that
 *       waits long wakes up many thousands of times a second.</li>
 *   <li>{@link #SLEEP} — calls {@link Thread#sleep(long, int) Thread.sleep(0, 1)}, relinquishing
 *       the OS thread for the minimum quanta. On Linux, it also returns after tens of microseconds.</li>
 *   <li>{@link #BACK_OFF} — spins first, then parks for longer and longer, see {@link SpinThenParkBackoff}.
 *       Low latency for short waits, and little CPU for long ones.</li>
 * </ul>
 */
public enum YieldStrategy {

    /**
     * CPU spin hint — no OS-level yielding. Best for latency-sensitive consumers with a fast producer.
     */
    SPIN {
        @Override
        public int yield(final int step) {
            Thread.onSpinWait();
            return step;
        }
    },

    /**
     * Park the thread for 1 nanosecond via {@link LockSupport}. Does not throw
     * {@link InterruptedException}; interrupt status is preserved by the JVM.
     */
    PARK {
        @Override
        public int yield(final int step) {
            LockSupport.parkNanos(1L);
            return step;
        }
    },

    /**
     * Sleep for the minimum OS quanta (0 ms + 1 ns). On interrupt, the thread's interrupt flag
     * is restored so the caller's interrupt check fires on the next iteration.
     */
    SLEEP {
        @Override
        public int yield(final int step) {
            try {
                Thread.sleep(0, 1);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return step;
        }
    },

    /**
     * Spins first, then parks for 1µs, 2µs, 4µs, and so on, up to about 1ms, see
     * {@link SpinThenParkBackoff#backOff(int, int)}. A thread that waits long wakes up about 1000 times a second,
     * and a thread that waits briefly notices new data within microseconds. Best for threads that may wait for a
     * long time, like threads that receive messages from a peer, which may be slow. Does not throw
     * {@link InterruptedException}: an interrupted thread doesn't wait, and its interrupt flag stays set.
     */
    BACK_OFF {
        @Override
        public int yield(final int step) {
            return SpinThenParkBackoff.backOff(step, BACK_OFF_MAX_PARK_SHIFT);
        }
    };

    /**
     * {@link #BACK_OFF} parks are capped at {@code 1µs << 10}, about 1ms. A thread that has waited that long is
     * unlikely to get data in the next microseconds, and a 1ms delay is small compared with the time it has
     * already waited.
     */
    private static final int BACK_OFF_MAX_PARK_SHIFT = 10;

    /**
     * Relinquish CPU control according to this strategy.
     *
     * @param step the current step of this wait: zero for the first call of a wait, then the value returned by
     *     the previous call. Only {@link #BACK_OFF} uses it, to wait longer and longer
     * @return the step to pass to the next call of the same wait
     */
    public abstract int yield(int step);
}
