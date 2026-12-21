// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.wiring.framework.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.consensus.wiring.framework.schedulers.builders.TaskSchedulerType.SEQUENTIAL;

import com.swirlds.base.time.Time;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.wiring.framework.WiringConfig;
import org.hiero.consensus.wiring.framework.schedulers.TaskScheduler;
import org.hiero.consensus.wiring.framework.wires.input.BindableInputWire;
import org.hiero.consensus.wiring.framework.wires.output.OutputWire;
import org.junit.jupiter.api.Test;

/**
 * {@code platform.wiring.healthMonitorEnabled}: with it off, an overloaded scheduler never produces a health report and
 * the model's unhealthy duration stays zero, so nothing that reacts to health (event creation, gossip permits and
 * broadcast, the transaction pool, PCES replay) ever sees an unhealthy system.
 */
class HealthMonitorEnabledTests {

    private static WiringConfig wiringConfig(final boolean healthMonitorEnabled) {
        return new WiringConfig(
                healthMonitorEnabled,
                false,
                0,
                8,
                500,
                Duration.ofMillis(1),
                Duration.ofSeconds(1),
                Duration.ofMinutes(10),
                Duration.ofSeconds(1));
    }

    /**
     * Runs a model with one scheduler that is over its capacity for the whole test, and collects the health reports.
     *
     * @param healthMonitorEnabled the setting under test
     * @param waitMillis how long to wait for a non-zero report
     * @return the non-zero health reports, and the model's unhealthy duration at the end
     */
    private static Result runOverloadedModel(final boolean healthMonitorEnabled, final long waitMillis)
            throws InterruptedException {
        final WiringModel model = WiringModelBuilder.create(new NoOpMetrics(), Time.getCurrent())
                .withWiringConfig(wiringConfig(healthMonitorEnabled))
                .build();

        final TaskScheduler<Void> stuck = model.<Void>schedulerBuilder("stuck")
                .withType(SEQUENTIAL)
                .withUnhandledTaskCapacity(1)
                .withUnhandledTaskMetricEnabled(true)
                .build();
        final BindableInputWire<Integer, Void> input = stuck.buildInputWire("work");
        final CountDownLatch release = new CountDownLatch(1);
        input.bindConsumer(_ -> {
            try {
                release.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        final List<Duration> unhealthyReports = new CopyOnWriteArrayList<>();
        final CountDownLatch reported = new CountDownLatch(1);
        final OutputWire<Duration> healthMonitor = model.getHealthMonitorWire();
        if (healthMonitorEnabled) {
            assertThat(healthMonitor).isNotNull();
        }
        if (healthMonitor != null) {
            healthMonitor.solderTo("healthConsumer", "health", duration -> {
                if (!duration.isZero()) {
                    unhealthyReports.add(duration);
                    reported.countDown();
                }
            });
        }

        model.start();
        try {
            // inject ignores the capacity: three tasks against a capacity of one, and the first one never finishes
            input.inject(1);
            input.inject(2);
            input.inject(3);
            assertThat(stuck.getUnprocessedTaskCount()).isGreaterThan(stuck.getCapacity());

            reported.await(waitMillis, TimeUnit.MILLISECONDS);
            return new Result(List.copyOf(unhealthyReports), model.getUnhealthyDuration());
        } finally {
            release.countDown();
            model.stop();
        }
    }

    private record Result(List<Duration> unhealthyReports, Duration unhealthyDuration) {}

    @Test
    void enabledReportsAnOverloadedScheduler() throws InterruptedException {
        final Result result = runOverloadedModel(true, 10_000);

        assertThat(result.unhealthyReports()).isNotEmpty();
        assertThat(result.unhealthyDuration()).isPositive();
    }

    @Test
    void disabledNeverReportsAndStaysHealthy() throws InterruptedException {
        final Result result = runOverloadedModel(false, 500);

        assertThat(result.unhealthyReports()).isEmpty();
        assertThat(result.unhealthyDuration()).isZero();
    }
}
