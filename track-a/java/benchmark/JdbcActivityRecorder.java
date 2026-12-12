package de.tum.cit.aet.artemis.quiz.benchmark;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.BatchUpdateException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.util.ClassUtils;

/**
 * Records every SQL statement and every reported row count that passes through a wrapped {@link DataSource}, on all threads.
 * <p>
 * {@code HibernateQueryInterceptor} only sees the SQL that Hibernate prepares on the calling thread. The benchmark also needs the
 * number of rows each statement wrote, which only the JDBC driver reports, and the work done on other threads, for example
 * statistics that the relational baseline updates on an executor after the request returned. Wrapping the driver-facing data
 * source captures both and works the same for PostgreSQL and MySQL.
 * <p>
 * An execution is recorded only when the driver returns. While a call is still running, {@link #inFlight()} is above zero and
 * {@link #millisSinceLastActivity()} is zero, so a measurement window cannot close in the middle of a slow statement.
 * <p>
 * Events of threads other than the foreground thread carry their origin: the outermost Artemis method on the stack, and whether it
 * is a {@code @Scheduled} method. Periodic jobs are not caused by the measured request and are reported apart from it.
 * <p>
 * Benchmark use only: the wrapper is installed by {@link JdbcActivityRecorderConfiguration} in a context of its own.
 */
public final class JdbcActivityRecorder {

    public static final JdbcActivityRecorder INSTANCE = new JdbcActivityRecorder(System::nanoTime);

    private static final String ARTEMIS_PACKAGE = "de.tum.cit.aet.artemis.";

    private static final String BENCHMARK_PACKAGE = JdbcActivityRecorder.class.getPackageName() + ".";

    /**
     * PREPARE: a statement was prepared (the unit {@code HibernateQueryInterceptor} counts). EXECUTE: a statement ran and the driver
     * reported how many rows it changed.
     */
    public enum Kind {
        PREPARE, EXECUTE
    }

    /**
     * One JDBC event.
     *
     * @param thread      the name of the thread that caused it
     * @param kind        prepare or execute
     * @param sql         the statement text
     * @param plain       true for a plain {@link Statement} that runs SQL without preparing it (counted as a statement on execution). Each entry of a
     *                        plain batch is its own event, because the entries can be different statements.
     * @param rows        rows the driver reported as changed; 0 for queries
     * @param batchSize   number of parameter sets executed (1 without batching)
     * @param rowsUnknown true if the driver did not report the row count of at least one batch entry, or a batch failed part way; then each
     *                        entry without a count counts as one row and the evidence is incomplete
     * @param origin      the outermost Artemis method on the stack ({@code Class.method}); null on the foreground thread or without an Artemis frame
     * @param periodic    true if the origin is a {@code @Scheduled} method, i.e. a periodic job that the measured request did not cause
     * @param parameters  the bound parameters by index, only while parameter capture is on (for {@code EXPLAIN ANALYZE}); otherwise null
     */
    public record Event(String thread, Kind kind, String sql, boolean plain, long rows, int batchSize, boolean rowsUnknown, String origin, boolean periodic,
            Map<Integer, Object> parameters) {
    }

    /**
     * A parameter bound with {@code setNull}: replaying it needs the SQL type.
     *
     * @param sqlType the {@link java.sql.Types} constant
     */
    public record NullParameter(int sqlType) {
    }

    private record Origin(String name, boolean periodic) {
    }

    private final ConcurrentLinkedQueue<Event> events = new ConcurrentLinkedQueue<>();

    private final LongSupplier nanoClock;

    private final AtomicLong lastActivityNanos;

    private final AtomicInteger inFlight = new AtomicInteger();

    private final ThreadLocal<Boolean> suppressed = ThreadLocal.withInitial(() -> false);

    private final Map<String, Boolean> scheduledMethods = new ConcurrentHashMap<>();

    private volatile boolean recording;

    private volatile boolean captureParameters;

    private volatile Thread foreground;

    /**
     * @param nanoClock the monotonic clock for the activity time, {@link System#nanoTime()} outside of tests
     */
    JdbcActivityRecorder(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.lastActivityNanos = new AtomicLong(nanoClock.getAsLong());
    }

    /**
     * Discards earlier events and starts recording.
     *
     * @param foregroundThread the thread that sends the measured requests; its events get no origin
     */
    public void start(Thread foregroundThread) {
        events.clear();
        foreground = foregroundThread;
        recording = true;
    }

    /**
     * Returns and removes the events recorded since the last drain, while recording continues.
     *
     * @return the events in the order they were recorded
     */
    public List<Event> drain() {
        List<Event> drained = new ArrayList<>();
        Event event;
        while ((event = events.poll()) != null) {
            drained.add(event);
        }
        return drained;
    }

    /**
     * Stops recording and returns the remaining events.
     *
     * @return the events recorded since the last drain
     */
    public List<Event> stop() {
        recording = false;
        captureParameters = false;
        return drain();
    }

    /**
     * Turns the capture of bound parameters on or off. Capture costs memory, so it is on only for the steps whose queries are explained.
     *
     * @param capture whether executions record their parameters
     */
    public void captureParameters(boolean capture) {
        captureParameters = capture;
    }

    /**
     * @return milliseconds since the last JDBC activity on any thread, including activity while not recording; 0 while a JDBC call runs
     */
    public long millisSinceLastActivity() {
        if (inFlight.get() > 0) {
            return 0;
        }
        return (nanoClock.getAsLong() - lastActivityNanos.get()) / 1_000_000;
    }

    /**
     * @return the number of JDBC calls (executions, commits, rollbacks) that have started and not yet returned, on all threads
     */
    public int inFlight() {
        return inFlight.get();
    }

    /**
     * Runs the action without recording its JDBC activity, for measurement queries of the benchmark itself.
     *
     * @param action the action to run
     * @param <T>    the result type
     * @return the result of the action
     * @throws Exception if the action fails
     */
    public <T> T withoutRecording(ThrowingSupplier<T> action) throws Exception {
        suppressed.set(true);
        try {
            return action.get();
        }
        finally {
            suppressed.set(false);
        }
    }

    /**
     * A supplier that may throw.
     *
     * @param <T> the result type
     */
    @FunctionalInterface
    public interface ThrowingSupplier<T> {

        T get() throws Exception;
    }

    private void touch() {
        lastActivityNanos.set(nanoClock.getAsLong());
    }

    private void record(Kind kind, String sql, boolean plain, long rows, int batchSize, boolean rowsUnknown, Map<Integer, Object> parameters) {
        if (suppressed.get()) {
            return;
        }
        touch();
        if (recording) {
            Thread thread = Thread.currentThread();
            Origin origin = thread == foreground ? null : origin();
            events.add(new Event(thread.getName(), kind, sql, plain, rows, batchSize, rowsUnknown, origin == null ? null : origin.name(), origin != null && origin.periodic(),
                    parameters));
        }
    }

    /**
     * The outermost Artemis frame is where the background task entered Artemis code: the {@code @Async} or {@code @Scheduled} method, or the lambda a
     * service handed to an executor.
     */
    private Origin origin() {
        Optional<StackWalker.StackFrame> outermost = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith(ARTEMIS_PACKAGE) && !frame.getClassName().startsWith(BENCHMARK_PACKAGE)).reduce((inner, outer) -> outer));
        // A CGLIB subclass (a bean with @Transactional or similar) overrides the method without its annotations; name and check the user class.
        return outermost.map(frame -> {
            Class<?> type = ClassUtils.getUserClass(frame.getDeclaringClass());
            return new Origin(simpleName(type) + "." + frame.getMethodName(), isScheduled(type, frame.getMethodName()));
        }).orElse(null);
    }

    private static String simpleName(Class<?> type) {
        return type.getName().substring(type.getName().lastIndexOf('.') + 1);
    }

    private boolean isScheduled(Class<?> type, String methodName) {
        return scheduledMethods.computeIfAbsent(type.getName() + "#" + methodName, key -> Arrays.stream(type.getDeclaredMethods())
                .anyMatch(method -> method.getName().equals(methodName) && (method.isAnnotationPresent(Scheduled.class) || method.isAnnotationPresent(Schedules.class))));
    }

    /**
     * Wraps the data source so that every connection it hands out reports to this recorder.
     *
     * @param dataSource the driver-facing data source (below the connection pool)
     * @return the recording data source
     */
    public DataSource wrap(DataSource dataSource) {
        return proxy(DataSource.class, dataSource, (target, method, arguments) -> {
            Object result = invoke(target, method, arguments);
            return result instanceof Connection connection && method.getName().equals("getConnection") ? wrapConnection(connection) : result;
        });
    }

    private Connection wrapConnection(Connection connection) {
        return proxy(Connection.class, connection, (target, method, arguments) -> {
            String name = method.getName();
            Object result = name.equals("commit") || name.equals("rollback") ? invokeInFlight(target, method, arguments) : invoke(target, method, arguments);
            if (result instanceof CallableStatement statement && name.equals("prepareCall")) {
                record(Kind.PREPARE, (String) arguments[0], false, 0, 1, false, null);
                return wrapStatement(CallableStatement.class, statement, (String) arguments[0]);
            }
            if (result instanceof PreparedStatement statement && name.equals("prepareStatement")) {
                record(Kind.PREPARE, (String) arguments[0], false, 0, 1, false, null);
                return wrapStatement(PreparedStatement.class, statement, (String) arguments[0]);
            }
            if (result instanceof Statement statement && name.equals("createStatement")) {
                return wrapStatement(Statement.class, statement, null);
            }
            return result;
        });
    }

    private <S extends Statement> S wrapStatement(Class<S> type, S statement, String preparedSql) {
        // A plain Statement collects its batch SQL itself; a prepared one repeats its own SQL.
        List<String> plainBatch = new ArrayList<>();
        Map<Integer, Object> parameters = new TreeMap<>();
        return proxy(type, statement, (target, method, arguments) -> {
            String name = method.getName();
            boolean plain = preparedSql == null;
            String sql = plain && arguments != null && arguments.length > 0 && arguments[0] instanceof String text ? text : preparedSql;
            if (name.equals("addBatch") && plain && sql != null) {
                plainBatch.add(sql);
            }
            if (name.equals("clearBatch")) {
                plainBatch.clear();
            }
            if (!plain && captureParameters) {
                captureParameter(name, arguments, parameters);
            }
            if (!name.startsWith("execute")) {
                return invoke(target, method, arguments);
            }
            // A TreeMap, because a parameter bound with setObject(index, null) has a null value.
            Map<Integer, Object> bound = !plain && captureParameters ? Collections.unmodifiableMap(new TreeMap<>(parameters)) : null;
            Object result;
            try {
                result = invokeInFlight(target, method, arguments);
            }
            catch (BatchUpdateException e) {
                // The driver ran part of the batch before it failed; its counts are the only evidence of the rows it wrote.
                long[] counts = e.getLargeUpdateCounts() != null ? e.getLargeUpdateCounts() : toLongs(e.getUpdateCounts());
                recordBatch(preparedSql, counts, plainBatch, true);
                throw e;
            }
            switch (name) {
                case "executeQuery" -> record(Kind.EXECUTE, sql, plain, 0, 1, false, bound);
                case "executeUpdate", "executeLargeUpdate" -> record(Kind.EXECUTE, sql, plain, ((Number) result).longValue(), 1, false, bound);
                case "execute" -> {
                    long updateCount = Boolean.TRUE.equals(result) ? 0 : ((Statement) target).getUpdateCount();
                    record(Kind.EXECUTE, sql, plain, Math.max(updateCount, 0), 1, false, bound);
                }
                case "executeBatch" -> recordBatch(preparedSql, toLongs((int[]) result), plainBatch, false);
                case "executeLargeBatch" -> recordBatch(preparedSql, (long[]) result, plainBatch, false);
                default -> {
                }
            }
            return result;
        });
    }

    private static void captureParameter(String name, Object[] arguments, Map<Integer, Object> parameters) {
        if (name.equals("clearParameters")) {
            parameters.clear();
        }
        else if (name.equals("setNull") && arguments.length >= 2 && arguments[0] instanceof Integer index) {
            parameters.put(index, new NullParameter((Integer) arguments[1]));
        }
        else if (name.startsWith("set") && arguments != null && arguments.length >= 2 && arguments[0] instanceof Integer index) {
            parameters.put(index, arguments[1]);
        }
    }

    /**
     * Runs a JDBC call and marks it as in flight while it runs, so that the database does not look quiet during a slow statement.
     */
    private Object invokeInFlight(Object target, Method method, Object[] arguments) throws Throwable {
        boolean tracked = !suppressed.get();
        if (tracked) {
            inFlight.incrementAndGet();
            touch();
        }
        try {
            return invoke(target, method, arguments);
        }
        finally {
            if (tracked) {
                touch();
                inFlight.decrementAndGet();
            }
        }
    }

    /**
     * A prepared batch repeats one statement, so it is one event. A plain batch can mix statement types, so each entry is one event with its own SQL
     * and row count; otherwise the type of the first entry would decide the category of every row.
     *
     * @param failed true if the batch threw part way: the counts cover only the entries the driver reports, so the evidence is incomplete
     */
    private void recordBatch(String preparedSql, long[] counts, List<String> plainBatch, boolean failed) {
        if (preparedSql != null) {
            long rows = 0;
            boolean unknown = failed;
            for (long count : counts) {
                rows += rowsOf(count);
                unknown |= count == Statement.SUCCESS_NO_INFO || count == Statement.EXECUTE_FAILED;
            }
            record(Kind.EXECUTE, preparedSql, false, rows, failed ? Math.max(counts.length, 1) : counts.length, unknown, null);
        }
        else {
            for (int i = 0; i < Math.max(counts.length, failed ? plainBatch.size() : 0); i++) {
                boolean reported = i < counts.length;
                long count = reported ? counts[i] : Statement.EXECUTE_FAILED;
                record(Kind.EXECUTE, i < plainBatch.size() ? plainBatch.get(i) : null, true, rowsOf(count), 1,
                        !reported || count == Statement.SUCCESS_NO_INFO || count == Statement.EXECUTE_FAILED, null);
            }
        }
        plainBatch.clear();
    }

    /**
     * @return the reported row count; an entry without a count ({@link Statement#SUCCESS_NO_INFO}) counts as one row, a failed entry as none
     */
    private static long rowsOf(long count) {
        return count >= 0 ? count : count == Statement.SUCCESS_NO_INFO ? 1 : 0;
    }

    private static long[] toLongs(int[] values) {
        if (values == null) {
            return new long[0];
        }
        long[] longs = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            longs[i] = values[i];
        }
        return longs;
    }

    @FunctionalInterface
    private interface Handler<T> {

        Object handle(T target, Method method, Object[] arguments) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, Handler<T> handler) {
        InvocationHandler invocationHandler = (proxy, method, arguments) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == arguments[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> invoke(target, method, arguments);
                };
            }
            return handler.handle(target, method, arguments);
        };
        return (T) Proxy.newProxyInstance(JdbcActivityRecorder.class.getClassLoader(), new Class<?>[] { type }, invocationHandler);
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        }
        catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
