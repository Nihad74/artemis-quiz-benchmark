package de.tum.cit.aet.artemis.quiz.benchmark;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Database work of one measured unit, derived from {@link JdbcActivityRecorder} events.
 *
 * @param statements           prepared statements plus plain statements (the unit {@code HibernateQueryInterceptor} counts)
 * @param selects              statements that read
 * @param inserts              INSERT statements
 * @param updates              UPDATE statements
 * @param deletes              DELETE statements
 * @param other                any other statement (for example DDL or session settings)
 * @param joins                occurrences of JOIN over all statements
 * @param maxJoinsPerStatement the most joins in a single statement
 * @param executions           executed parameter sets, so a batch of 25 inserts counts 25
 * @param rowsInserted         rows the driver reported as inserted
 * @param rowsUpdated          rows the driver reported as updated
 * @param rowsDeleted          rows the driver reported as deleted
 * @param rowCountsIncomplete  true if the driver did not report a row count for some batch entry
 */
public record SqlSummary(int statements, int selects, int inserts, int updates, int deletes, int other, int joins, int maxJoinsPerStatement, long executions, long rowsInserted,
        long rowsUpdated, long rowsDeleted, boolean rowCountsIncomplete) {

    private static final Pattern LEADING_COMMENTS = Pattern.compile("^(\\s*/\\*.*?\\*/)*\\s*", Pattern.DOTALL);

    private static final Pattern JOIN = Pattern.compile("\\bjoin\\b", Pattern.CASE_INSENSITIVE);

    /**
     * The kind of a statement, from its first keyword.
     */
    public enum StatementType {

        SELECT, INSERT, UPDATE, DELETE, OTHER;

        /**
         * @param sql the statement text
         * @return its type
         */
        public static StatementType of(String sql) {
            if (sql == null) {
                return OTHER;
            }
            String text = LEADING_COMMENTS.matcher(sql).replaceFirst("").toLowerCase(Locale.ROOT);
            if (text.startsWith("select") || text.startsWith("with") || text.startsWith("(select")) {
                return SELECT;
            }
            if (text.startsWith("insert")) {
                return INSERT;
            }
            if (text.startsWith("update")) {
                return UPDATE;
            }
            if (text.startsWith("delete")) {
                return DELETE;
            }
            return OTHER;
        }
    }

    /**
     * @param sql the statement text
     * @return how often JOIN occurs in it
     */
    public static int countJoins(String sql) {
        if (sql == null) {
            return 0;
        }
        Matcher matcher = JOIN.matcher(sql);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    /**
     * Summarizes events.
     *
     * @param events the events of one unit
     * @return the summary
     */
    public static SqlSummary of(List<JdbcActivityRecorder.Event> events) {
        int statements = 0, selects = 0, inserts = 0, updates = 0, deletes = 0, other = 0, joins = 0, maxJoins = 0;
        long executions = 0, rowsInserted = 0, rowsUpdated = 0, rowsDeleted = 0;
        boolean incomplete = false;
        for (JdbcActivityRecorder.Event event : events) {
            StatementType type = StatementType.of(event.sql());
            boolean countsAsStatement = event.kind() == JdbcActivityRecorder.Kind.PREPARE || event.plain();
            if (countsAsStatement) {
                statements++;
                switch (type) {
                    case SELECT -> selects++;
                    case INSERT -> inserts++;
                    case UPDATE -> updates++;
                    case DELETE -> deletes++;
                    case OTHER -> other++;
                }
                int statementJoins = countJoins(event.sql());
                joins += statementJoins;
                maxJoins = Math.max(maxJoins, statementJoins);
            }
            if (event.kind() == JdbcActivityRecorder.Kind.EXECUTE) {
                executions += event.batchSize();
                incomplete |= event.rowsUnknown();
                switch (type) {
                    case INSERT -> rowsInserted += event.rows();
                    case UPDATE -> rowsUpdated += event.rows();
                    case DELETE -> rowsDeleted += event.rows();
                    default -> {
                    }
                }
            }
        }
        return new SqlSummary(statements, selects, inserts, updates, deletes, other, joins, maxJoins, executions, rowsInserted, rowsUpdated, rowsDeleted, incomplete);
    }

    /**
     * @return all rows written (inserted, updated or deleted)
     */
    public long rowsWritten() {
        return rowsInserted + rowsUpdated + rowsDeleted;
    }
}
