package de.tum.cit.aet.artemis.quiz.benchmark;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * The Track A result of one workflow at one input size, written as one JSON file.
 *
 * @param workflow         the workflow name, for example {@code quiz-lifecycle}
 * @param questionType     the question type of the quiz, or {@code mixed}
 * @param students         the number of students (the input size)
 * @param questionsPerQuiz the number of questions in the quiz
 * @param repetition       1 for the first run of a configuration, 2 for its repeat (repeatability check)
 * @param environment      where, on which commit, and with which benchmark code the measurement ran
 * @param steps            per request type: the spread over all students
 * @param rowCounters      the cross-check of the JDBC row counts against the database's own counters
 * @param semantics        what both compared commits must agree on (decision D19): questions, stored answers, scores, statistics
 * @param queryPlans       {@code EXPLAIN ANALYZE} of the statistics queries (decision D8); empty if the database does not support it
 * @param excludedPools    thread pools that ran a task for the whole calibration period and are therefore not awaited
 * @param requests         every measured request
 */
public record WorkflowMeasurement(String workflow, String questionType, int students, int questionsPerQuiz, int repetition, Environment environment, List<StepSummary> steps,
        RowCounterCheck rowCounters, SemanticFingerprint.Semantics semantics, List<QueryPlans.Plan> queryPlans, List<String> excludedPools, List<RequestMeasurement> requests) {

    /**
     * @param commit             the measured commit (the {@code develop} commit the benchmark branch is based on)
     * @param benchmarkHead      the commit of the benchmark branch that ran
     * @param benchmarkDirty     true if the benchmark sources had uncommitted changes
     * @param toolRevision       SHA-256 of the shared benchmark sources (all files of the package except the commit adapter); equal on all compared commits
     * @param adapterRevision    SHA-256 of {@code QuizBenchmarkAdapter.java}, the only file that may differ between compared commits
     * @param datasetFingerprint SHA-256 of the quiz definition and the answers every student sends
     * @param databaseProduct    database product name
     * @param databaseVersion    database version
     * @param javaVersion        Java runtime version
     * @param measuredAt         ISO-8601 timestamp
     */
    public record Environment(String commit, String benchmarkHead, boolean benchmarkDirty, String toolRevision, String adapterRevision, String datasetFingerprint,
            String databaseProduct, String databaseVersion, String javaVersion, String measuredAt) {
    }

    /**
     * One request, or one server call without HTTP.
     *
     * @param step                  the request type, for example {@code submit}
     * @param student               the 1-based index of the student, 0 for instructor and server steps
     * @param method                HTTP method, or {@code CALL}
     * @param path                  request path, or the called method
     * @param status                HTTP status, 0 for a call
     * @param durationMicros        time in the server, informational only (Track A does not measure time)
     * @param requestThread         database work on the request thread (synchronous work)
     * @param otherThreads          database work on other threads that the step caused (asynchronous work), per origin
     *                                  ({@code thread pool / outermost Artemis method})
     * @param periodicJobs          database work of {@code @Scheduled} jobs that ran during the window; not caused by the step, so reported apart
     * @param settled               false if work was still in progress when the window closed at its deadline
     * @param unsettledReasons      what was still running at the deadline; empty if settled
     * @param deferredTasks         one-shot tasks scheduled beyond the wait horizon when the window closed (for example the end of the quiz)
     * @param waitedMillis          how long the window waited for background work after the request returned
     * @param responseBytes         response body size
     * @param responseGzipBytes     response body size after gzip
     * @param interceptorStatements statements {@code HibernateQueryInterceptor} counted on the request thread, as a cross-check
     * @param sql                   the statements of the request thread, for the first and the last student only
     */
    public record RequestMeasurement(String step, int student, String method, String path, int status, long durationMicros, SqlSummary requestThread,
            Map<String, SqlSummary> otherThreads, Map<String, SqlSummary> periodicJobs, boolean settled, List<String> unsettledReasons, int deferredTasks, long waitedMillis,
            long responseBytes, long responseGzipBytes, Long interceptorStatements, List<String> sql) {
    }

    /**
     * The spread of one request type over all students.
     *
     * @param step                       the request type
     * @param requests                   number of requests
     * @param statementsMin              fewest statements of one request (request thread)
     * @param statementsMax              most statements of one request (request thread)
     * @param statementsMean             mean statements per request (request thread)
     * @param maxJoinsPerStatement       most joins in a single statement of any request of the step
     * @param rowsWrittenTotal           rows written by all requests (request thread)
     * @param rowsWrittenMax             most rows written by one request (request thread)
     * @param otherThreadStatementsTotal statements the step caused on other threads
     * @param otherThreadRowsTotal       rows the step caused on other threads
     * @param periodicStatementsTotal    statements of periodic jobs during the step's windows (not caused by the step)
     * @param responseBytesMean          mean response size
     * @param responseGzipBytesMean      mean gzip response size
     * @param interceptorMismatches      requests whose statement count differs from {@code HibernateQueryInterceptor}
     * @param unsettled                  requests whose window closed at the deadline with work still in progress
     */
    public record StepSummary(String step, int requests, int statementsMin, int statementsMax, double statementsMean, int maxJoinsPerStatement, long rowsWrittenTotal,
            long rowsWrittenMax, long otherThreadStatementsTotal, long otherThreadRowsTotal, long periodicStatementsTotal, double responseBytesMean, double responseGzipBytesMean,
            int interceptorMismatches, int unsettled) {

        /**
         * @param requests all measured requests
         * @return one summary per step, in order of first appearance
         */
        public static List<StepSummary> of(List<RequestMeasurement> requests) {
            Map<String, List<RequestMeasurement>> byStep = new LinkedHashMap<>();
            requests.forEach(request -> byStep.computeIfAbsent(request.step(), key -> new ArrayList<>()).add(request));
            List<StepSummary> summaries = new ArrayList<>();
            byStep.forEach((step, list) -> {
                ToLongFunction<RequestMeasurement> statements = request -> request.requestThread().statements();
                ToLongFunction<RequestMeasurement> rows = request -> request.requestThread().rowsWritten();
                long otherStatements = list.stream().flatMap(request -> request.otherThreads().values().stream()).mapToLong(SqlSummary::statements).sum();
                long otherRows = list.stream().flatMap(request -> request.otherThreads().values().stream()).mapToLong(SqlSummary::rowsWritten).sum();
                long periodicStatements = list.stream().flatMap(request -> request.periodicJobs().values().stream()).mapToLong(SqlSummary::statements).sum();
                int mismatches = (int) list.stream()
                        .filter(request -> request.interceptorStatements() != null && request.interceptorStatements() != request.requestThread().statements()).count();
                int unsettled = (int) list.stream().filter(request -> !request.settled()).count();
                summaries.add(new StepSummary(step, list.size(), (int) list.stream().mapToLong(statements).min().orElse(0),
                        (int) list.stream().mapToLong(statements).max().orElse(0), list.stream().mapToLong(statements).average().orElse(0),
                        list.stream().mapToInt(request -> request.requestThread().maxJoinsPerStatement()).max().orElse(0), list.stream().mapToLong(rows).sum(),
                        list.stream().mapToLong(rows).max().orElse(0), otherStatements, otherRows, periodicStatements,
                        list.stream().mapToLong(RequestMeasurement::responseBytes).average().orElse(0),
                        list.stream().mapToLong(RequestMeasurement::responseGzipBytes).average().orElse(0), mismatches, unsettled));
            });
            return summaries;
        }
    }

    /**
     * Compares the rows the JDBC driver reported for the whole workflow (all threads) with PostgreSQL's per-table counters.
     *
     * @param source           {@code pg_stat_user_tables}, or {@code unavailable} on other databases
     * @param available        false if the database offers no row counters; then {@code matched} says nothing
     * @param jdbc             rows reported by the driver
     * @param database         rows counted by the database; null if unavailable
     * @param matched          true if both agree; false if they differ or the check is unavailable
     * @param waitedMillis     how long the database took to publish its counters (until they matched, or until the wait ended)
     * @param databasePerTable the database's counters per changed table
     */
    public record RowCounterCheck(String source, boolean available, PostgresRowCounters.TableRows jdbc, PostgresRowCounters.TableRows database, boolean matched, long waitedMillis,
            Map<String, PostgresRowCounters.TableRows> databasePerTable) {
    }
}
