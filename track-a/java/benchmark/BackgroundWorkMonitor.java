package de.tum.cit.aet.artemis.quiz.benchmark;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

/**
 * Tells whether the server still has work in progress that a measured request may have caused: tasks running or queued on its thread pools,
 * one-shot tasks scheduled to run soon, borrowed database connections, and JDBC calls in flight.
 * <p>
 * A quiet database alone is not enough. A task can wait in a queue, or work for a while between two statements, longer than any fixed quiet
 * period; its statements would then be counted in the next step or lost at the end of the run. The monitor finds the pools by walking the
 * singletons of the Spring context, including executors that services keep in private fields, so it works the same on every compared commit.
 * <p>
 * Periodic tasks are not awaited while they wait for their next run, because they never finish; when one runs, its pool is busy and the
 * window stays open until it is done. One-shot tasks scheduled further ahead than the horizon (for example the end of a one-hour quiz) are
 * counted as deferred and reported.
 */
public final class BackgroundWorkMonitor {

    private static final String ARTEMIS_PACKAGE = "de.tum.cit.aet.";

    private static final int MAX_FIELD_DEPTH = 3;

    /**
     * What is still running.
     *
     * @param busy          one line per pool, connection pool, or JDBC counter with work in progress; empty if nothing runs
     * @param deferredTasks one-shot tasks scheduled further ahead than the horizon
     */
    public record Status(List<String> busy, int deferredTasks) {
    }

    /**
     * The result of waiting for a measurement window to close.
     *
     * @param settled       true if the server was idle for the quiet period before the deadline
     * @param reasons       what was still running at the deadline; empty if settled
     * @param deferredTasks one-shot tasks scheduled beyond the horizon when the window closed
     * @param waitedMillis  how long the wait took
     */
    public record Settlement(boolean settled, List<String> reasons, int deferredTasks, long waitedMillis) {
    }

    /**
     * Sleeps between two polls; replaced in tests.
     */
    @FunctionalInterface
    public interface Sleeper {

        void sleep(long millis) throws InterruptedException;
    }

    private final ConfigurableListableBeanFactory beanFactory;

    private final HikariDataSource connectionPool;

    private final JdbcActivityRecorder recorder;

    private final long horizonMillis;

    private final Map<ThreadPoolExecutor, String> pools = new IdentityHashMap<>();

    private final Set<ThreadPoolExecutor> excluded = Collections.newSetFromMap(new IdentityHashMap<>());

    private int scannedSingletons = -1;

    /**
     * @param beanFactory    the bean factory whose singletons are searched for thread pools; null to watch only {@code fixedPools}
     * @param connectionPool the connection pool whose borrowed connections count as work in progress; may be null
     * @param recorder       the recorder whose in-flight JDBC calls count as work in progress
     * @param horizonMillis  one-shot tasks due within this time are awaited, later ones are reported as deferred
     * @param fixedPools     pools to watch in addition to the discovered ones, by name
     */
    public BackgroundWorkMonitor(ConfigurableListableBeanFactory beanFactory, HikariDataSource connectionPool, JdbcActivityRecorder recorder, long horizonMillis,
            Map<String, ThreadPoolExecutor> fixedPools) {
        this.beanFactory = beanFactory;
        this.connectionPool = connectionPool;
        this.recorder = recorder;
        this.horizonMillis = horizonMillis;
        fixedPools.forEach((name, pool) -> pools.put(pool, name));
    }

    /**
     * @return the work in progress now, awaiting one-shot tasks within the configured horizon
     */
    public Status status() {
        return status(horizonMillis);
    }

    /**
     * @param horizon one-shot tasks due within this many milliseconds count as work in progress; a wider horizon lets the server finish its startup
     *                    tasks before a run starts
     * @return the work in progress now
     */
    public Status status(long horizon) {
        refresh();
        List<String> busy = new ArrayList<>();
        int deferred = 0;
        int inFlight = recorder.inFlight();
        if (inFlight > 0) {
            busy.add("jdbc: " + inFlight + " call(s) in flight");
        }
        HikariPoolMXBean hikari = connectionPool == null ? null : connectionPool.getHikariPoolMXBean();
        if (hikari != null && hikari.getActiveConnections() > 0) {
            busy.add("connection pool: " + hikari.getActiveConnections() + " connection(s) borrowed");
        }
        for (Map.Entry<ThreadPoolExecutor, String> entry : snapshotPools().entrySet()) {
            if (excluded.contains(entry.getKey())) {
                continue;
            }
            PoolState state = state(entry.getKey(), horizon);
            deferred += state.deferred();
            if (state.running() > 0 || state.waiting() > 0) {
                busy.add(entry.getValue() + ": " + state.running() + " running, " + state.waiting() + " waiting");
            }
        }
        if (!ForkJoinPool.commonPool().isQuiescent()) {
            busy.add("ForkJoinPool.commonPool: active");
        }
        return new Status(busy, deferred);
    }

    /**
     * Excludes pools that run a task for the whole observation period, such as listener loops that never return. They would keep every
     * window open. Their database work is still recorded, but later tasks on an excluded pool are not awaited either, so a run with an
     * excluded pool does not count: the scenario fails it and the comparison rejects it. Excluding instead of timing out names the pool.
     *
     * @param observeMillis how long to observe
     * @param clock         the clock in milliseconds
     * @param sleeper       how to wait between samples
     * @return the names of the excluded pools
     * @throws InterruptedException if interrupted while waiting
     */
    public List<String> excludeLongRunning(long observeMillis, LongSupplier clock, Sleeper sleeper) throws InterruptedException {
        refresh();
        Map<ThreadPoolExecutor, String> candidates = new IdentityHashMap<>(snapshotPools());
        long start = clock.getAsLong();
        do {
            candidates.keySet().removeIf(pool -> pool.getActiveCount() == 0);
            sleeper.sleep(20);
        }
        while (!candidates.isEmpty() && clock.getAsLong() - start < observeMillis);
        excluded.addAll(candidates.keySet());
        return candidates.values().stream().sorted().toList();
    }

    /**
     * Waits until no JDBC activity happened and no work was in progress for {@code quietMillis}, or until {@code maxMillis} passed.
     *
     * @param status      the current work in progress
     * @param recorder    the recorder that knows the time of the last JDBC activity
     * @param quietMillis how long everything must stay idle
     * @param maxMillis   how long to wait at most
     * @param clock       the clock in milliseconds
     * @param sleeper     how to wait between polls
     * @return whether the window settled, and what was still running if not
     * @throws InterruptedException if interrupted while waiting
     */
    public static Settlement awaitSettled(Supplier<Status> status, JdbcActivityRecorder recorder, long quietMillis, long maxMillis, LongSupplier clock, Sleeper sleeper)
            throws InterruptedException {
        long start = clock.getAsLong();
        long lastBusy = start;
        while (true) {
            Status now = status.get();
            long time = clock.getAsLong();
            if (!now.busy().isEmpty()) {
                lastBusy = time;
            }
            if (now.busy().isEmpty() && time - lastBusy >= quietMillis && recorder.millisSinceLastActivity() >= quietMillis) {
                return new Settlement(true, List.of(), now.deferredTasks(), time - start);
            }
            if (time - start >= maxMillis) {
                List<String> reasons = now.busy().isEmpty() ? List.of("database activity within the last " + quietMillis + " ms") : now.busy();
                return new Settlement(false, reasons, now.deferredTasks(), time - start);
            }
            sleeper.sleep(10);
        }
    }

    private record PoolState(int running, int waiting, int deferred) {
    }

    private PoolState state(ThreadPoolExecutor pool, long horizon) {
        int waiting = 0;
        int deferred = 0;
        for (Runnable task : pool.getQueue().toArray(new Runnable[0])) {
            if (task instanceof RunnableScheduledFuture<?> scheduled) {
                if (scheduled.isPeriodic() || scheduled.isDone() || isScheduledMethod(scheduled)) {
                    continue;
                }
                if (scheduled.getDelay(TimeUnit.MILLISECONDS) <= horizon) {
                    waiting++;
                }
                else {
                    deferred++;
                }
            }
            else {
                waiting++;
            }
        }
        return new PoolState(pool.getActiveCount(), waiting, deferred);
    }

    private static final String SPRING_TASK_PREFIX = "DelegatingErrorHandlingRunnable for ";

    private final Map<String, Boolean> scheduledMethodTasks = new ConcurrentHashMap<>();

    /**
     * Spring runs a {@code @Scheduled(cron = ...)} method as a chain of one-shot tasks that reschedule themselves after each run. The executor reports
     * them as not periodic, but they are; a wide horizon would otherwise wait for them forever. The JDK exposes the wrapped task only in the string form
     * of the queue entry ({@code ... [Wrapped task = DelegatingErrorHandlingRunnable for pkg.Class.method]}), so the method is resolved from there and
     * counted as periodic if it is a {@code @Scheduled} method.
     */
    private boolean isScheduledMethod(RunnableScheduledFuture<?> scheduled) {
        String text = scheduled.toString();
        int start = text.indexOf(SPRING_TASK_PREFIX);
        if (start < 0) {
            return false;
        }
        String qualifiedMethod = text.substring(start + SPRING_TASK_PREFIX.length()).replaceAll("]+$", "").trim();
        return scheduledMethodTasks.computeIfAbsent(qualifiedMethod, BackgroundWorkMonitor::isScheduledMethod);
    }

    private static boolean isScheduledMethod(String qualifiedMethod) {
        int dot = qualifiedMethod.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        try {
            Class<?> type = Class.forName(qualifiedMethod.substring(0, dot), false, BackgroundWorkMonitor.class.getClassLoader());
            String name = qualifiedMethod.substring(dot + 1);
            return Arrays.stream(type.getDeclaredMethods())
                    .anyMatch(method -> method.getName().equals(name) && (method.isAnnotationPresent(Scheduled.class) || method.isAnnotationPresent(Schedules.class)));
        }
        catch (ClassNotFoundException | LinkageError notAClass) {
            return false;
        }
    }

    private synchronized Map<ThreadPoolExecutor, String> snapshotPools() {
        return new LinkedHashMap<>(pools);
    }

    /**
     * Searches the singletons again whenever their number changed: Artemis creates many beans lazily on first use.
     */
    private synchronized void refresh() {
        if (beanFactory == null || beanFactory.getSingletonCount() == scannedSingletons) {
            return;
        }
        scannedSingletons = beanFactory.getSingletonCount();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String name : beanFactory.getSingletonNames()) {
            // getSingleton returns only beans that exist already; it never creates a lazy bean, which could run queries of its own.
            collect(name, beanFactory.getSingleton(name), 0, visited);
        }
    }

    private void collect(String label, Object candidate, int depth, Set<Object> visited) {
        if (candidate == null || depth > MAX_FIELD_DEPTH || !visited.add(candidate)) {
            return;
        }
        Object target = AopProxyUtils.getSingletonTarget(candidate);
        Object object = target != null ? target : candidate;
        try {
            if (object instanceof ThreadPoolTaskExecutor executor) {
                pools.putIfAbsent(executor.getThreadPoolExecutor(), label);
            }
            else if (object instanceof ThreadPoolTaskScheduler scheduler) {
                pools.putIfAbsent(scheduler.getScheduledThreadPoolExecutor(), label);
            }
            else if (object instanceof ThreadPoolExecutor executor) {
                pools.putIfAbsent(executor, label);
            }
        }
        catch (IllegalStateException notInitialized) {
            // An executor that is not initialized yet has no pool; the next refresh finds it.
            scannedSingletons = -1;
        }
        if (object.getClass().getName().startsWith(ARTEMIS_PACKAGE) && !object.getClass().getName().startsWith(JdbcActivityRecorder.class.getPackageName())) {
            for (Class<?> type = object.getClass(); type != null && type.getName().startsWith(ARTEMIS_PACKAGE); type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (holdsExecutor(field) && field.trySetAccessible()) {
                        try {
                            collect(label + "." + field.getName(), field.get(Modifier.isStatic(field.getModifiers()) ? null : object), depth + 1, visited);
                        }
                        catch (IllegalAccessException ignored) {
                            // trySetAccessible succeeded, so this does not happen
                        }
                    }
                }
            }
        }
    }

    private static boolean holdsExecutor(Field field) {
        return Executor.class.isAssignableFrom(field.getType()) || TaskScheduler.class.isAssignableFrom(field.getType());
    }
}
