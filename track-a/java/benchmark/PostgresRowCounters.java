package de.tum.cit.aet.artemis.quiz.benchmark;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;

import javax.sql.DataSource;

/**
 * Reads the cumulative per-table row counters of PostgreSQL ({@code pg_stat_user_tables}).
 * <p>
 * PostgreSQL publishes these counters per backend and only when the backend is idle: at most once per second, and at the latest about
 * ten seconds after the last activity. The benchmark therefore waits for them and records how long that took.
 */
public final class PostgresRowCounters {

    /**
     * Rows a table gained, changed or lost.
     *
     * @param inserted rows inserted
     * @param updated  rows updated
     * @param deleted  rows deleted
     */
    public record TableRows(long inserted, long updated, long deleted) {

        TableRows minus(TableRows other) {
            return new TableRows(inserted - other.inserted, updated - other.updated, deleted - other.deleted);
        }

        boolean isZero() {
            return inserted == 0 && updated == 0 && deleted == 0;
        }
    }

    private final DataSource dataSource;

    public PostgresRowCounters(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * @return true if the data source is PostgreSQL
     * @throws Exception if the database cannot be reached
     */
    public boolean isSupported() throws Exception {
        return JdbcActivityRecorder.INSTANCE.withoutRecording(() -> {
            try (Connection connection = dataSource.getConnection()) {
                return connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT).contains("postgres");
            }
        });
    }

    /**
     * @return the current counters per table
     * @throws Exception if the query fails
     */
    public Map<String, TableRows> snapshot() throws Exception {
        return JdbcActivityRecorder.INSTANCE.withoutRecording(() -> {
            Map<String, TableRows> counters = new TreeMap<>();
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                // Statistics are cached per transaction, and the pool hands out connections without auto-commit.
                try (ResultSet result = statement.executeQuery("SELECT relname, n_tup_ins, n_tup_upd, n_tup_del FROM pg_stat_user_tables")) {
                    while (result.next()) {
                        counters.put(result.getString(1), new TableRows(result.getLong(2), result.getLong(3), result.getLong(4)));
                    }
                }
                connection.rollback();
            }
            return counters;
        });
    }

    /**
     * @param before an earlier snapshot
     * @param after  a later snapshot
     * @return the tables whose counters changed, with the change
     */
    public static Map<String, TableRows> delta(Map<String, TableRows> before, Map<String, TableRows> after) {
        Map<String, TableRows> delta = new TreeMap<>();
        after.forEach((table, rows) -> {
            TableRows change = rows.minus(before.getOrDefault(table, new TableRows(0, 0, 0)));
            if (!change.isZero()) {
                delta.put(table, change);
            }
        });
        return delta;
    }

    /**
     * @param delta changed tables
     * @return the sum over all tables
     */
    public static TableRows total(Map<String, TableRows> delta) {
        long inserted = 0, updated = 0, deleted = 0;
        for (TableRows rows : delta.values()) {
            inserted += rows.inserted();
            updated += rows.updated();
            deleted += rows.deleted();
        }
        return new TableRows(inserted, updated, deleted);
    }

    /**
     * Waits until the counters have not changed for the given time, so that work done before is fully published.
     *
     * @param quietMillis how long the counters must stay unchanged
     * @param maxMillis   the longest time to wait
     * @return the last snapshot
     * @throws Exception if a query fails
     */
    public Map<String, TableRows> awaitStable(long quietMillis, long maxMillis) throws Exception {
        long start = System.currentTimeMillis();
        Map<String, TableRows> last = snapshot();
        long lastChange = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < maxMillis) {
            Thread.sleep(250);
            Map<String, TableRows> current = snapshot();
            if (!current.equals(last)) {
                last = current;
                lastChange = System.currentTimeMillis();
            }
            else if (System.currentTimeMillis() - lastChange >= quietMillis) {
                break;
            }
        }
        return last;
    }
}
