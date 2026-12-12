package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import de.tum.cit.aet.artemis.quiz.benchmarkfixture.ScheduledJobFixture;

/**
 * Checks the statement and row counts of {@link JdbcActivityRecorder} against a real JDBC driver (in-memory H2).
 * <p>
 * Each test uses its own recorder with a controlled clock, so it neither shares the benchmark singleton nor depends on scheduling.
 */
class JdbcActivityRecorderTest {

    private final AtomicLong nanos = new AtomicLong();

    private final JdbcActivityRecorder recorder = new JdbcActivityRecorder(nanos::get);

    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:recorder-" + UUID.randomUUID();
        DataSource driver = mock(DataSource.class);
        when(driver.getConnection()).thenAnswer(invocation -> DriverManager.getConnection(url));
        connection = recorder.wrap(driver).getConnection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("create table answer (id int primary key, points int)");
        }
        recorder.start(Thread.currentThread());
    }

    @AfterEach
    void tearDown() throws Exception {
        recorder.stop();
        connection.close();
    }

    @Test
    void preparedStatementsReportOneStatementPerPrepareAndTheDriverRowCounts() throws Exception {
        try (PreparedStatement insert = connection.prepareStatement("insert into answer (id, points) values (?, ?)")) {
            for (int id = 1; id <= 3; id++) {
                insert.setInt(1, id);
                insert.setInt(2, 0);
                insert.addBatch();
            }
            insert.executeBatch();
            insert.setInt(1, 4);
            insert.setInt(2, 0);
            insert.executeUpdate();
        }
        try (PreparedStatement update = connection.prepareStatement("update answer set points = 1 where id > ?")) {
            update.setInt(1, 1);
            update.executeUpdate();
        }
        try (PreparedStatement delete = connection.prepareStatement("delete from answer where id = ?")) {
            delete.setInt(1, 4);
            assertThat(delete.execute()).isFalse();
        }
        try (PreparedStatement select = connection.prepareStatement("select a.id from answer a join answer b on a.id = b.id left join answer c on c.id = a.id");
                ResultSet ignored = select.executeQuery()) {
            assertThat(ignored.next()).isTrue();
        }

        SqlSummary summary = SqlSummary.of(recorder.drain());

        assertThat(summary.statements()).isEqualTo(4);
        assertThat(List.of(summary.selects(), summary.inserts(), summary.updates(), summary.deletes(), summary.other())).containsExactly(1, 1, 1, 1, 0);
        // 3 batch entries + 1 insert + 1 update + 1 delete + 1 query
        assertThat(summary.executions()).isEqualTo(7);
        assertThat(summary.rowsInserted()).isEqualTo(4);
        assertThat(summary.rowsUpdated()).isEqualTo(3);
        assertThat(summary.rowsDeleted()).isEqualTo(1);
        assertThat(summary.joins()).isEqualTo(2);
        assertThat(summary.maxJoinsPerStatement()).isEqualTo(2);
        assertThat(summary.rowCountsIncomplete()).isFalse();
    }

    @Test
    void plainStatementsCountOnExecutionAndEachBatchEntryKeepsItsType() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("insert into answer (id, points) values (1, 0)");
            statement.execute("update answer set points = 2");
            statement.addBatch("delete from answer");
            statement.clearBatch();
            statement.addBatch("insert into answer (id, points) values (2, 0)");
            statement.addBatch("update answer set points = 3 where id = 1");
            statement.addBatch("delete from answer where id = 2");
            statement.executeBatch();
        }

        List<JdbcActivityRecorder.Event> events = recorder.drain();
        SqlSummary summary = SqlSummary.of(events);

        // Each SQL text that a plain statement runs is one statement, also inside a batch.
        assertThat(summary.statements()).isEqualTo(5);
        assertThat(summary.executions()).isEqualTo(5);
        assertThat(List.of(summary.inserts(), summary.updates(), summary.deletes())).containsExactly(2, 2, 1);
        assertThat(List.of(summary.rowsInserted(), summary.rowsUpdated(), summary.rowsDeleted())).containsExactly(2L, 2L, 1L);
        assertThat(events.subList(2, 5)).extracting(JdbcActivityRecorder.Event::sql).containsExactly("insert into answer (id, points) values (2, 0)",
                "update answer set points = 3 where id = 1", "delete from answer where id = 2");
        assertThat(events).allMatch(JdbcActivityRecorder.Event::plain);
    }

    @Test
    void unknownBatchRowCountsCountOneRowEachAndAreFlagged() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.executeBatch()).thenReturn(new int[] { Statement.SUCCESS_NO_INFO, 2, Statement.SUCCESS_NO_INFO, Statement.EXECUTE_FAILED });
        Connection driverConnection = mock(Connection.class);
        when(driverConnection.prepareStatement(anyString())).thenReturn(statement);
        DataSource driver = mock(DataSource.class);
        when(driver.getConnection()).thenReturn(driverConnection);

        recorder.wrap(driver).getConnection().prepareStatement("update answer set points = ? where id = ?").executeBatch();

        SqlSummary summary = SqlSummary.of(recorder.drain());
        assertThat(summary.rowsUpdated()).isEqualTo(4);
        assertThat(summary.executions()).isEqualTo(4);
        assertThat(summary.rowCountsIncomplete()).isTrue();
    }

    /**
     * Regression: the recorder used to record an execution only when it returned, so a statement that ran longer than the quiet period let the
     * measurement window close while it was still running; its rows then went to the next step or were lost after the last one.
     */
    @Test
    void aRunningStatementKeepsTheDatabaseBusyUntilItReturns() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.executeUpdate()).thenAnswer(invocation -> {
            started.countDown();
            release.await();
            return 1;
        });
        Connection driverConnection = mock(Connection.class);
        when(driverConnection.prepareStatement(anyString())).thenReturn(statement);
        DataSource driver = mock(DataSource.class);
        when(driver.getConnection()).thenReturn(driverConnection);
        Connection slow = recorder.wrap(driver).getConnection();
        Thread worker = new Thread(() -> {
            try {
                slow.prepareStatement("update answer set points = 1").executeUpdate();
            }
            catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }, "artemis-task-1");
        worker.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(10));

        assertThat(recorder.inFlight()).isEqualTo(1);
        assertThat(recorder.millisSinceLastActivity()).isZero();
        AtomicLong millis = new AtomicLong();
        BackgroundWorkMonitor idlePools = new BackgroundWorkMonitor(null, null, recorder, 10_000, Map.of());
        BackgroundWorkMonitor.Settlement settlement = BackgroundWorkMonitor.awaitSettled(idlePools::status, recorder, 250, 1_000, millis::get, millis::addAndGet);
        assertThat(settlement.settled()).isFalse();
        assertThat(settlement.reasons()).containsExactly("jdbc: 1 call(s) in flight");

        release.countDown();
        worker.join();
        assertThat(recorder.inFlight()).isZero();
        assertThat(SqlSummary.of(recorder.drain()).rowsUpdated()).isEqualTo(1);
    }

    @Test
    void aFailedBatchKeepsThePartialRowCountsAsIncompleteEvidence() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.executeBatch()).thenThrow(new BatchUpdateException(new int[] { 1, 1 }));
        Connection driverConnection = mock(Connection.class);
        when(driverConnection.prepareStatement(anyString())).thenReturn(statement);
        DataSource driver = mock(DataSource.class);
        when(driver.getConnection()).thenReturn(driverConnection);

        PreparedStatement batch = recorder.wrap(driver).getConnection().prepareStatement("insert into answer (id, points) values (?, ?)");
        assertThatThrownBy(batch::executeBatch).isInstanceOf(BatchUpdateException.class);

        SqlSummary summary = SqlSummary.of(recorder.drain());
        assertThat(summary.rowsInserted()).isEqualTo(2);
        assertThat(summary.rowCountsIncomplete()).isTrue();
        assertThat(recorder.inFlight()).isZero();
    }

    @Test
    void backgroundEventsNameTheirOriginAndWhetherItIsAPeriodicJob() throws Exception {
        AtomicLong ids = new AtomicLong();
        Runnable insert = () -> {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("insert into answer (id, points) values (" + ids.incrementAndGet() + ", 0)");
            }
            catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        };
        ScheduledJobFixture jobs = new ScheduledJobFixture(insert);
        Thread worker = new Thread(() -> {
            jobs.runPeriodic();
            jobs.runOnce();
        }, "taskScheduler-1");
        worker.start();
        worker.join();
        jobs.runOnce();

        List<JdbcActivityRecorder.Event> events = recorder.drain();
        assertThat(events).extracting(JdbcActivityRecorder.Event::origin, JdbcActivityRecorder.Event::periodic).containsExactly(
                org.assertj.core.groups.Tuple.tuple("ScheduledJobFixture.runPeriodic", true), org.assertj.core.groups.Tuple.tuple("ScheduledJobFixture.runOnce", false),
                org.assertj.core.groups.Tuple.tuple(null, false));
    }

    @Test
    void eventsCarryTheThreadThatCausedThem() throws Exception {
        Thread worker = new Thread(() -> {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("insert into answer (id, points) values (1, 0)");
            }
            catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }, "quiz-statistics-7");
        worker.start();
        worker.join();

        assertThat(recorder.drain()).extracting(JdbcActivityRecorder.Event::thread).containsExactly("quiz-statistics-7");
    }

    @Test
    void measurementQueriesAreNeitherRecordedNorActivity() throws Exception {
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
        recorder.withoutRecording(() -> {
            try (Statement statement = connection.createStatement(); ResultSet ignored = statement.executeQuery("select count(*) from answer")) {
                return ignored.next();
            }
        });

        assertThat(recorder.drain()).isEmpty();
        assertThat(recorder.millisSinceLastActivity()).isEqualTo(50);
    }

    @Test
    void activityAfterStopIsNotRecordedButResetsTheIdleTime() throws Exception {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(5));
        recorder.stop();
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("insert into answer (id, points) values (1, 0)");
        }

        assertThat(recorder.drain()).isEmpty();
        assertThat(recorder.millisSinceLastActivity()).isZero();
    }
}
