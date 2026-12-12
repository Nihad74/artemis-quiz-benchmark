package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

import de.tum.cit.aet.artemis.quiz.benchmarkfixture.ScheduledJobFixture;

/**
 * Checks when {@link BackgroundWorkMonitor} reports work in progress, and when a measurement window closes.
 */
class BackgroundWorkMonitorTest {

    private final CountDownLatch release = new CountDownLatch(1);

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());

    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);

    private final JdbcActivityRecorder recorder = new JdbcActivityRecorder(() -> 0);

    private final BackgroundWorkMonitor monitor = new BackgroundWorkMonitor(null, null, recorder, 10_000, Map.of("executor", executor, "scheduler", scheduler));

    @AfterEach
    void tearDown() {
        release.countDown();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    /**
     * Regression: a task that waits in a queue, or works between two statements, made no JDBC activity, so the window closed and its statements were
     * counted in the next step.
     */
    @Test
    void runningAndQueuedTasksAreWorkInProgress() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        executor.execute(() -> {
            started.countDown();
            await(release);
        });
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(monitor.status().busy()).containsExactly("executor: 1 running, 0 waiting");

        executor.execute(() -> {
        });
        assertThat(monitor.status().busy()).containsExactly("executor: 1 running, 1 waiting");
    }

    @Test
    void oneShotTasksAreAwaitedWithinTheHorizonOnlyAndPeriodicTasksNotWhileWaiting() {
        scheduler.schedule(() -> {
        }, 1, TimeUnit.HOURS);
        scheduler.scheduleAtFixedRate(() -> {
        }, 1, 1, TimeUnit.HOURS);

        BackgroundWorkMonitor.Status farAhead = monitor.status();
        assertThat(farAhead.busy()).isEmpty();
        assertThat(farAhead.deferredTasks()).isEqualTo(1);

        scheduler.schedule(() -> {
        }, 5, TimeUnit.SECONDS);
        assertThat(monitor.status().busy()).containsExactly("scheduler: 0 running, 1 waiting");
    }

    /**
     * Regression: Spring runs a {@code @Scheduled(cron = ...)} method as a chain of one-shot tasks, which the executor reports as not periodic; a run waited
     * for the next minute's run forever. Other one-shot tasks are still awaited.
     */
    @Test
    void scheduledCronMethodsAreNotAwaitedWhileTheyWaitButOtherTriggerTasksAre() throws Exception {
        ThreadPoolTaskScheduler taskScheduler = new ThreadPoolTaskScheduler();
        taskScheduler.initialize();
        try {
            ScheduledJobFixture jobs = new ScheduledJobFixture(() -> {
            });
            taskScheduler.schedule(new ScheduledMethodRunnable(jobs, ScheduledJobFixture.class.getMethod("runPeriodic")), new CronTrigger("0 * * * * *"));
            BackgroundWorkMonitor cron = new BackgroundWorkMonitor(null, null, recorder, 10_000, Map.of("taskScheduler", taskScheduler.getScheduledThreadPoolExecutor()));
            assertThat(cron.status(60_000).busy()).isEmpty();

            taskScheduler.schedule(jobs::runOnce, new CronTrigger("0 * * * * *"));
            assertThat(cron.status(60_000).busy()).containsExactly("taskScheduler: 0 running, 1 waiting");
        }
        finally {
            taskScheduler.shutdown();
        }
    }

    @Test
    void poolsThatRunATaskForTheWholeObservationAreExcluded() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        executor.execute(() -> {
            started.countDown();
            await(release);
        });
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        AtomicLong millis = new AtomicLong();

        assertThat(monitor.excludeLongRunning(3_000, millis::get, millis::addAndGet)).containsExactly("executor");
        assertThat(monitor.status().busy()).isEmpty();
    }

    @Test
    void aWindowClosesOnlyAfterTheWorkFinishedAndTheQuietPeriodPassed() throws Exception {
        AtomicLong millis = new AtomicLong();
        BackgroundWorkMonitor.Settlement settlement = BackgroundWorkMonitor.awaitSettled(
                () -> new BackgroundWorkMonitor.Status(millis.get() < 500 ? List.of("executor: 1 running, 0 waiting") : List.of(), 2), idleRecorder(millis), 250, 30_000,
                millis::get, millis::addAndGet);

        assertThat(settlement.settled()).isTrue();
        // Busy until 500 ms (last busy poll at 490 ms), then idle for the quiet period of 250 ms.
        assertThat(settlement.waitedMillis()).isEqualTo(740);
        assertThat(settlement.deferredTasks()).isEqualTo(2);
    }

    @Test
    void aWindowThatNeverGetsIdleClosesAtTheDeadlineAndNamesTheWork() throws Exception {
        AtomicLong millis = new AtomicLong();
        BackgroundWorkMonitor.Settlement settlement = BackgroundWorkMonitor.awaitSettled(() -> new BackgroundWorkMonitor.Status(List.of("executor: 1 running, 0 waiting"), 0),
                idleRecorder(millis), 250, 30_000, millis::get, millis::addAndGet);

        assertThat(settlement.settled()).isFalse();
        assertThat(settlement.reasons()).containsExactly("executor: 1 running, 0 waiting");
        assertThat(settlement.waitedMillis()).isEqualTo(30_000);
    }

    /**
     * A recorder whose last activity lies far in the past of the given clock.
     */
    private static JdbcActivityRecorder idleRecorder(AtomicLong millis) {
        return new JdbcActivityRecorder(() -> TimeUnit.MILLISECONDS.toNanos(millis.get() + 1_000_000));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
