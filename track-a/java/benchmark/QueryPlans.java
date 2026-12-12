package de.tum.cit.aet.artemis.quiz.benchmark;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decision D8: {@code EXPLAIN (ANALYZE, BUFFERS)} of the queries behind the statistics pages, on PostgreSQL.
 * <p>
 * Statement counts do not show how much data a query reads. The plan does: the scans, the rows each one produces and filters away, and the buffers
 * it touches. The first request of each step is replayed completely: every SELECT it executed, in order, each with the parameters it bound,
 * after the step's measurement window closed. Summing the plans therefore gives the work of one whole request, repeated executions included;
 * one plan per distinct SQL text would understate a request that runs the same query many times with different parameters. The replay runs
 * each query a second time, so the timings in the plans are warm-cache timings; the thesis uses the row and buffer counts, not the times.
 */
public final class QueryPlans {

    /**
     * The plan of one query.
     *
     * @param step             the step that ran the query
     * @param sql              the query
     * @param planningMillis   planning time reported by PostgreSQL
     * @param executionMillis  execution time reported by PostgreSQL (warm cache, informational)
     * @param rows             rows the query returned
     * @param sharedHitBlocks  shared buffer blocks found in the cache
     * @param sharedReadBlocks shared buffer blocks read from disk
     * @param scans            one line per scan node: node type, relation, rows produced, rows removed by a filter, loops
     */
    public record Plan(String step, String sql, double planningMillis, double executionMillis, long rows, long sharedHitBlocks, long sharedReadBlocks, List<String> scans) {
    }

    /**
     * Parses the JSON text PostgreSQL returns; the test passes the object mapper of its commit.
     */
    @FunctionalInterface
    public interface JsonReader {

        List<Map<String, Object>> read(String json) throws Exception;
    }

    private QueryPlans() {
    }

    /**
     * Explains every SELECT execution of the request, if it is the first request of its step.
     *
     * @param connection     a connection outside the measurement
     * @param step           the step
     * @param events         the request-thread events of the request
     * @param explainedSteps the steps explained so far; updated
     * @param json           the JSON reader
     * @return one plan per SELECT execution, or nothing if the step was explained before
     * @throws Exception if a query cannot be explained
     */
    public static List<Plan> explain(Connection connection, String step, List<JdbcActivityRecorder.Event> events, Set<String> explainedSteps, JsonReader json) throws Exception {
        List<Plan> plans = new ArrayList<>();
        if (!explainedSteps.add(step)) {
            return plans;
        }
        for (JdbcActivityRecorder.Event event : events) {
            if (event.kind() != JdbcActivityRecorder.Kind.EXECUTE || event.parameters() == null || SqlSummary.StatementType.of(event.sql()) != SqlSummary.StatementType.SELECT) {
                continue;
            }
            try (PreparedStatement statement = connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + event.sql())) {
                for (Map.Entry<Integer, Object> parameter : event.parameters().entrySet()) {
                    if (parameter.getValue() instanceof JdbcActivityRecorder.NullParameter nullParameter) {
                        statement.setNull(parameter.getKey(), nullParameter.sqlType());
                    }
                    else {
                        statement.setObject(parameter.getKey(), parameter.getValue());
                    }
                }
                try (ResultSet result = statement.executeQuery()) {
                    result.next();
                    plans.add(summarize(step, event.sql(), json.read(result.getString(1)).getFirst()));
                }
            }
            finally {
                connection.rollback();
            }
        }
        return plans;
    }

    @SuppressWarnings("unchecked")
    private static Plan summarize(String step, String sql, Map<String, Object> explain) {
        Map<String, Object> root = (Map<String, Object>) explain.get("Plan");
        List<String> scans = new ArrayList<>();
        collectScans(root, scans);
        return new Plan(step, sql, number(explain.get("Planning Time")), number(explain.get("Execution Time")), (long) number(root.get("Actual Rows")),
                (long) number(root.get("Shared Hit Blocks")), (long) number(root.get("Shared Read Blocks")), scans);
    }

    @SuppressWarnings("unchecked")
    private static void collectScans(Map<String, Object> node, List<String> scans) {
        String type = String.valueOf(node.get("Node Type"));
        if (type.contains("Scan")) {
            scans.add("%s on %s: rows=%d removed by filter=%d loops=%d".formatted(type, node.getOrDefault("Relation Name", node.get("Index Name")),
                    (long) number(node.get("Actual Rows")), (long) number(node.get("Rows Removed by Filter")), (long) number(node.get("Actual Loops"))));
        }
        Object children = node.get("Plans");
        if (children instanceof List<?> list) {
            list.forEach(child -> collectScans((Map<String, Object>) child, scans));
        }
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0;
    }
}
