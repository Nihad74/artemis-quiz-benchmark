package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import de.tum.cit.aet.artemis.quiz.benchmark.JdbcActivityRecorder.Event;
import de.tum.cit.aet.artemis.quiz.benchmark.JdbcActivityRecorder.Kind;
import de.tum.cit.aet.artemis.quiz.benchmark.SqlSummary.StatementType;
import de.tum.cit.aet.artemis.quiz.benchmark.WorkflowMeasurement.RequestMeasurement;
import de.tum.cit.aet.artemis.quiz.benchmark.WorkflowMeasurement.StepSummary;

/**
 * Checks how {@link SqlSummary} classifies and counts statements, and how {@link StepSummary} aggregates requests.
 */
class SqlSummaryTest {

    @Test
    void statementTypeComesFromTheFirstKeywordAfterComments() {
        assertThat(StatementType.of("/* load QuizExercise */ select q.id from exercise q")).isEqualTo(StatementType.SELECT);
        assertThat(StatementType.of("  WITH recent AS (select 1) select * from recent")).isEqualTo(StatementType.SELECT);
        assertThat(StatementType.of("(select 1) union (select 2)")).isEqualTo(StatementType.SELECT);
        assertThat(StatementType.of("insert into result (id) values (?)")).isEqualTo(StatementType.INSERT);
        assertThat(StatementType.of("/* a */ /* b */\nUPDATE submitted_answer set points = ?")).isEqualTo(StatementType.UPDATE);
        assertThat(StatementType.of("delete from submitted_answer where id = ?")).isEqualTo(StatementType.DELETE);
        assertThat(StatementType.of("SET TIME ZONE 'UTC'")).isEqualTo(StatementType.OTHER);
        assertThat(StatementType.of(null)).isEqualTo(StatementType.OTHER);
    }

    @Test
    void joinsCountTheJoinKeywordOnly() {
        assertThat(SqlSummary.countJoins("select * from a left join b on b.a = a.id inner join c on true CROSS JOIN d join e on true")).isEqualTo(4);
        assertThat(SqlSummary.countJoins("select join_table.joined from join_table")).isZero();
        assertThat(SqlSummary.countJoins(null)).isZero();
    }

    @Test
    void preparedStatementsCountOnPrepareAndRowsOnExecution() {
        String insert = "insert into submitted_answer (id) values (?)";
        String select = "select * from a join b on true join c on true";
        List<Event> events = List.of(event(Kind.PREPARE, insert, false, 0, 1), event(Kind.EXECUTE, insert, false, 25, 25), event(Kind.EXECUTE, insert, false, 3, 3),
                event(Kind.PREPARE, select, false, 0, 1), event(Kind.EXECUTE, select, false, 0, 1), event(Kind.EXECUTE, "delete from result", true, 2, 1),
                event(Kind.EXECUTE, "update result set score = 1", true, 4, 1));

        SqlSummary summary = SqlSummary.of(events);

        assertThat(summary.statements()).isEqualTo(4);
        assertThat(List.of(summary.selects(), summary.inserts(), summary.updates(), summary.deletes(), summary.other())).containsExactly(1, 1, 1, 1, 0);
        assertThat(summary.executions()).isEqualTo(31);
        assertThat(List.of(summary.rowsInserted(), summary.rowsUpdated(), summary.rowsDeleted())).containsExactly(28L, 4L, 2L);
        assertThat(summary.rowsWritten()).isEqualTo(34);
        assertThat(summary.joins()).isEqualTo(2);
        assertThat(summary.maxJoinsPerStatement()).isEqualTo(2);
    }

    @Test
    void stepSummaryAggregatesPerStepInOrderOfFirstAppearance() {
        List<RequestMeasurement> requests = List.of(request("save", 1, summary(30, 1, 10), Map.of("pool", summary(1, 0, 2)), Map.of("cron", summary(7, 0, 9)), true, 300L, 100, 40),
                request("submit", 1, summary(200, 3, 11), Map.of(), Map.of(), true, 200L, 50, 20),
                request("save", 2, summary(40, 2, 20), Map.of("pool", summary(3, 0, 5)), Map.of(), false, 41L, 300, 60),
                request("save", 3, summary(35, 4, 0), Map.of(), Map.of(), true, null, 200, 50));

        List<StepSummary> steps = StepSummary.of(requests);

        assertThat(steps).extracting(StepSummary::step).containsExactly("save", "submit");
        StepSummary save = steps.getFirst();
        assertThat(save.requests()).isEqualTo(3);
        assertThat(save.statementsMin()).isEqualTo(30);
        assertThat(save.statementsMax()).isEqualTo(40);
        assertThat(save.statementsMean()).isEqualTo(35.0);
        assertThat(save.maxJoinsPerStatement()).isEqualTo(4);
        assertThat(save.rowsWrittenTotal()).isEqualTo(30);
        assertThat(save.rowsWrittenMax()).isEqualTo(20);
        // Caused work on other threads counts; periodic jobs are reported apart and never added to the step.
        assertThat(save.otherThreadStatementsTotal()).isEqualTo(4);
        assertThat(save.otherThreadRowsTotal()).isEqualTo(7);
        assertThat(save.periodicStatementsTotal()).isEqualTo(7);
        assertThat(save.unsettled()).isEqualTo(1);
        assertThat(save.responseBytesMean()).isEqualTo(200.0);
        assertThat(save.responseGzipBytesMean()).isEqualTo(50.0);
        // student 1 differs (300 vs 30), student 2 differs (41 vs 40), student 3 has no interceptor count
        assertThat(save.interceptorMismatches()).isEqualTo(2);
        // 200 is outside the Long cache, so a reference comparison would report a mismatch
        assertThat(steps.get(1).interceptorMismatches()).isZero();
    }

    private static Event event(Kind kind, String sql, boolean plain, long rows, int batchSize) {
        return new Event("main", kind, sql, plain, rows, batchSize, false, null, false, null);
    }

    private static SqlSummary summary(int statements, int maxJoins, long rowsUpdated) {
        return new SqlSummary(statements, statements, 0, 0, 0, 0, maxJoins, maxJoins, statements, 0, rowsUpdated, 0, false);
    }

    private static RequestMeasurement request(String step, int student, SqlSummary requestThread, Map<String, SqlSummary> otherThreads, Map<String, SqlSummary> periodicJobs,
            boolean settled, Long interceptorStatements, long bytes, long gzipBytes) {
        return new RequestMeasurement(step, student, "POST", "/api/quiz/x", 200, 0, requestThread, otherThreads, periodicJobs, settled,
                settled ? List.of() : List.of("pool: 1 running"), 0, 0, bytes, gzipBytes, interceptorStatements, null);
    }
}
