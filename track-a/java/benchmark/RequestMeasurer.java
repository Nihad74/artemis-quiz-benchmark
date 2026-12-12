package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import de.tum.cit.aet.artemis.core.util.HibernateQueryInterceptor;
import de.tum.cit.aet.artemis.core.util.RequestUtilService;

/**
 * Sends one request through MockMvc and measures its database work and response size.
 * <p>
 * The measurement window starts right before the request. It ends when no JDBC call is in flight, no thread pool runs or queues a task, no
 * one-shot task is due within the horizon, and no connection is borrowed, and all of this has held for {@link #QUIET_MILLIS} (see
 * {@link BackgroundWorkMonitor}). Work that the request hands to other threads is therefore part of its window. Everything between two windows,
 * for example switching the user, is kept only for the workflow totals.
 */
public final class RequestMeasurer {

    static final long QUIET_MILLIS = 250;

    /**
     * A deadline, not a sleep: the window closes as soon as the server is idle. A window that reaches it is marked as not settled.
     */
    static final long MAX_SETTLE_MILLIS = 30_000;

    private final RequestUtilService request;

    private final HibernateQueryInterceptor queryInterceptor;

    private final BackgroundWorkMonitor backgroundWork;

    private final List<JdbcActivityRecorder.Event> allEvents = new ArrayList<>();

    private final List<WorkflowMeasurement.RequestMeasurement> measurements = new ArrayList<>();

    private List<JdbcActivityRecorder.Event> lastRequestThreadEvents = List.of();

    public RequestMeasurer(RequestUtilService request, HibernateQueryInterceptor queryInterceptor, BackgroundWorkMonitor backgroundWork) {
        this.request = request;
        this.queryInterceptor = queryInterceptor;
        this.backgroundWork = backgroundWork;
    }

    /**
     * Starts recording. Call after the test data has been created, on the thread that sends the requests.
     */
    public void start() {
        JdbcActivityRecorder.INSTANCE.start(Thread.currentThread());
    }

    /**
     * Stops recording after all background work has finished.
     *
     * @return all events of the workflow, on all threads, including those between requests
     * @throws InterruptedException if interrupted while waiting
     */
    public List<JdbcActivityRecorder.Event> stop() throws InterruptedException {
        BackgroundWorkMonitor.Settlement settlement = awaitSettled();
        allEvents.addAll(JdbcActivityRecorder.INSTANCE.stop());
        assertThat(settlement.settled()).as("background work after the last step: %s", settlement.reasons()).isTrue();
        return List.copyOf(allEvents);
    }

    /**
     * @return the measured requests
     */
    public List<WorkflowMeasurement.RequestMeasurement> measurements() {
        return List.copyOf(measurements);
    }

    /**
     * @return the events of the request thread in the last window, with bound parameters if capture was on
     */
    public List<JdbcActivityRecorder.Event> lastRequestThreadEvents() {
        return lastRequestThreadEvents;
    }

    /**
     * Sends the request and records its measurement.
     *
     * @param step    the request type
     * @param student the 1-based student index
     * @param builder the request
     * @param keepSql whether to keep the statement texts of the request thread
     * @return the MockMvc result
     * @throws Exception if the request cannot be sent
     */
    public MvcResult measure(String step, int student, AbstractMockHttpServletRequestBuilder<?> builder, boolean keepSql) throws Exception {
        MvcResult[] result = new MvcResult[1];
        measureWindow(step, student, keepSql, () -> {
            result[0] = request.performMvcRequest(builder).andReturn();
            request.restoreSecurityContext();
        }, () -> {
            MockHttpServletRequest sent = result[0].getRequest();
            byte[] body = result[0].getResponse().getContentAsByteArray();
            return new Response(sent.getMethod(), sent.getRequestURI(), result[0].getResponse().getStatus(), body.length, gzipSize(body));
        });
        assertThat(result[0].getResponse().getStatus()).as("%s of student %d: %s", step, student, result[0].getResponse().getContentAsString()).isBetween(200, 299);
        return result[0];
    }

    /**
     * Runs a server operation that has no HTTP request, for example the scheduled quiz evaluation, and records its measurement.
     *
     * @param step      the operation name
     * @param operation a description such as the called method, stored as the path
     * @param call      the operation
     * @throws Exception if the operation fails
     */
    public void measureCall(String step, String operation, ThrowingRunnable call) throws Exception {
        measureWindow(step, 0, true, call, () -> new Response("CALL", operation, 0, 0, 0));
    }

    /**
     * An operation that may throw.
     */
    @FunctionalInterface
    public interface ThrowingRunnable {

        void run() throws Exception;
    }

    private record Response(String method, String path, int status, long bytes, long gzipBytes) {
    }

    @FunctionalInterface
    private interface ResponseReader {

        Response read() throws Exception;
    }

    private void measureWindow(String step, int student, boolean keepSql, ThrowingRunnable call, ResponseReader responseReader) throws Exception {
        allEvents.addAll(JdbcActivityRecorder.INSTANCE.drain());
        String requestThread = Thread.currentThread().getName();
        queryInterceptor.startQueryCount();

        long start = System.nanoTime();
        call.run();
        long durationMicros = (System.nanoTime() - start) / 1000;
        Long interceptorStatements = queryInterceptor.getQueryCount();

        BackgroundWorkMonitor.Settlement settlement = awaitSettled();
        List<JdbcActivityRecorder.Event> events = JdbcActivityRecorder.INSTANCE.drain();
        allEvents.addAll(events);

        List<JdbcActivityRecorder.Event> own = events.stream().filter(event -> event.thread().equals(requestThread)).toList();
        Map<String, SqlSummary> caused = summarizeOthers(events, requestThread, false);
        Map<String, SqlSummary> periodic = summarizeOthers(events, requestThread, true);
        List<String> sql = keepSql ? own.stream().filter(event -> event.kind() == JdbcActivityRecorder.Kind.PREPARE || event.plain()).map(JdbcActivityRecorder.Event::sql).toList()
                : null;
        lastRequestThreadEvents = own;

        Response response = responseReader.read();
        measurements.add(new WorkflowMeasurement.RequestMeasurement(step, student, response.method(), response.path(), response.status(), durationMicros, SqlSummary.of(own),
                caused, periodic, settlement.settled(), settlement.reasons(), settlement.deferredTasks(), settlement.waitedMillis(), response.bytes(), response.gzipBytes(),
                interceptorStatements, sql));
    }

    private static Map<String, SqlSummary> summarizeOthers(List<JdbcActivityRecorder.Event> events, String requestThread, boolean periodic) {
        return events.stream().filter(event -> !event.thread().equals(requestThread) && event.periodic() == periodic)
                .collect(Collectors.groupingBy(RequestMeasurer::originKey, TreeMap::new, Collectors.collectingAndThen(Collectors.toList(), SqlSummary::of)));
    }

    /**
     * Thread pools number their threads; grouping by pool and origin keeps the result comparable between runs and names the code that did the work.
     */
    static String originKey(JdbcActivityRecorder.Event event) {
        String pool = event.thread().replaceAll("[-_ #]?\\d+$", "");
        return pool + " / " + (event.origin() == null ? "-" : event.origin());
    }

    private BackgroundWorkMonitor.Settlement awaitSettled() throws InterruptedException {
        return BackgroundWorkMonitor.awaitSettled(backgroundWork::status, JdbcActivityRecorder.INSTANCE, QUIET_MILLIS, MAX_SETTLE_MILLIS, System::currentTimeMillis, Thread::sleep);
    }

    private static long gzipSize(byte[] body) throws IOException {
        if (body.length == 0) {
            return 0;
        }
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(body);
        }
        return compressed.size();
    }
}
