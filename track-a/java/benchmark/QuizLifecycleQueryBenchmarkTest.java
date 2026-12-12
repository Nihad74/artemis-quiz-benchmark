package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.zaxxer.hikari.HikariDataSource;

import de.tum.cit.aet.artemis.course.domain.Course;
import de.tum.cit.aet.artemis.quiz.domain.DragAndDropQuestion;
import de.tum.cit.aet.artemis.quiz.domain.QuizExercise;
import de.tum.cit.aet.artemis.quiz.domain.QuizMode;
import de.tum.cit.aet.artemis.quiz.domain.QuizQuestion;
import de.tum.cit.aet.artemis.quiz.domain.QuizSubmission;
import de.tum.cit.aet.artemis.quiz.dto.exercise.QuizExerciseCreateDTO;
import de.tum.cit.aet.artemis.quiz.dto.exercise.QuizExerciseReEvaluateDTO;
import de.tum.cit.aet.artemis.quiz.dto.exercise.UpdateQuizExerciseDTO;
import de.tum.cit.aet.artemis.quiz.repository.QuizSubmissionRepository;
import de.tum.cit.aet.artemis.quiz.service.QuizSubmissionService;
import de.tum.cit.aet.artemis.quiz.test_repository.QuizExerciseTestRepository;
import de.tum.cit.aet.artemis.quiz.util.QuizExerciseFactory;
import de.tum.cit.aet.artemis.quiz.util.QuizExerciseUtilService;
import de.tum.cit.aet.artemis.shared.base.AbstractSpringIntegrationIndependentTest;

/**
 * Track A of the quiz benchmark: the whole life of one synchronized course quiz, measured request by request.
 * <p>
 * Workflow catalog (decision D4): the instructor creates, updates and starts the quiz; every student loads it, starts the
 * participation, saves once and submits; the quiz ends and the server evaluates it; the instructor opens every statistics page;
 * the instructor re-evaluates the quiz. Input sizes (decision D9): 1, 10 and 100 students for every question type with 10 questions;
 * 1, 10 and 100 questions for the mixed quiz with 10 students; and a repeat of the mixed quiz with 100 students to check that the counts
 * repeat. Everything that differs between compared commits is in {@link QuizBenchmarkAdapter}.
 * <p>
 * Every run also records what both commits must agree on (decision D19, {@link SemanticFingerprint}): the quiz definition, the stored
 * answers, every student's score and the statistics, after the evaluation and after the re-evaluation. It records {@code EXPLAIN ANALYZE}
 * of the statistics queries (decision D8, {@link QueryPlans}).
 * <p>
 * Writes one JSON file per run to {@code build/benchmark/track-a/<commit>/}. Opt-in:
 *
 * <pre>
 * ./gradlew test --tests "QuizLifecycleQueryBenchmarkTest" -Dartemis.benchmark=true -x webapp
 * </pre>
 */
@EnabledIfSystemProperty(named = "artemis.benchmark", matches = "true")
@Import(JdbcActivityRecorderConfiguration.class)
class QuizLifecycleQueryBenchmarkTest extends AbstractSpringIntegrationIndependentTest {

    private static final Logger log = LoggerFactory.getLogger(QuizLifecycleQueryBenchmarkTest.class);

    private static final int DURATION_SECONDS = 3600;

    /**
     * One-shot tasks due within this time are awaited before a window closes; later ones (such as the end of the one-hour quiz) are reported as deferred.
     */
    private static final long TASK_HORIZON_MILLIS = 10_000;

    /**
     * Before a run, one-shot tasks due within this time (the startup tasks of the server) are awaited.
     */
    private static final long STARTUP_HORIZON_MILLIS = 60_000;

    private static final Path BENCHMARK_SOURCES = Path.of("src", "test", "java", "de", "tum", "cit", "aet", "artemis", "quiz", "benchmark");

    private static final String ADAPTER_FILE = "QuizBenchmarkAdapter.java";

    /**
     * The question types of decision D4. A mixed quiz cycles through the three types: 4 multiple-choice, 3 drag-and-drop and 3
     * short-answer questions for ten questions.
     */
    enum QuestionKind {

        MULTIPLE_CHOICE("mc", () -> QuizExerciseFactory.createMultipleChoiceQuestion()), DRAG_AND_DROP("dd", () -> QuizExerciseFactory.createDragAndDropQuestion()),
        SHORT_ANSWER("sa", () -> QuizExerciseFactory.createShortAnswerQuestion()), MIXED("mx", null);

        private final String code;

        private final Supplier<QuizQuestion> factory;

        QuestionKind(String code, Supplier<QuizQuestion> factory) {
            this.code = code;
            this.factory = factory;
        }

        QuizQuestion create(int index) {
            if (this == MIXED) {
                return List.of(MULTIPLE_CHOICE, DRAG_AND_DROP, SHORT_ANSWER).get(index % 3).create(index);
            }
            return factory.get();
        }

        String fileName() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    @Autowired
    private QuizExerciseUtilService quizExerciseUtilService;

    @Autowired
    private QuizExerciseTestRepository quizExerciseTestRepository;

    @Autowired
    private QuizSubmissionRepository quizSubmissionRepository;

    @Autowired
    private QuizSubmissionService quizSubmissionService;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ConfigurableApplicationContext applicationContext;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /**
     * All runs, or those whose name ({@code <type>-s<students>-q<questions>-r<repetition>}, for example {@code mixed-s001-q010-r1}) matches the regular
     * expression in the environment variable {@code BENCHMARK_RUNS}, for a pilot run.
     */
    static Stream<Arguments> runs() {
        Stream<Arguments> students = Stream.of(QuestionKind.values()).flatMap(kind -> Stream.of(1, 10, 100).map(count -> Arguments.of(kind, count, 10, 1)));
        Stream<Arguments> questions = Stream.of(1, 100).map(count -> Arguments.of(QuestionKind.MIXED, 10, count, 1));
        Stream<Arguments> repeat = Stream.of(Arguments.of(QuestionKind.MIXED, 100, 10, 2));
        String filter = System.getenv().getOrDefault("BENCHMARK_RUNS", ".*");
        return Stream.of(students, questions, repeat).flatMap(stream -> stream).filter(run -> {
            Object[] values = run.get();
            return "%s-s%03d-q%03d-r%d".formatted(((QuestionKind) values[0]).fileName(), values[1], values[2], values[3]).matches(filter);
        });
    }

    @ParameterizedTest(name = "{0}, {1} students, {2} questions, repetition {3}")
    @MethodSource("runs")
    @WithMockUser(username = "admin", roles = "ADMIN")
    void quizLifecycle(QuestionKind kind, int students, int questions, int repetition) throws Exception {
        QuizBenchmarkAdapter adapter = new QuizBenchmarkAdapter(quizExerciseTestRepository);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setReadOnly(true);
        String prefix = "qb%s%03dq%03dr%dx".formatted(kind.code, students, questions, repetition);
        String instructor = prefix + "instructor1";

        // Setup, not measured: users and an empty course.
        userUtilService.addUsers(prefix, students, 0, 0, 1);
        Course course = quizExerciseUtilService.createAndSaveCourse(null, ZonedDateTime.now().minusDays(1), ZonedDateTime.now().plusDays(2), Set.of());
        userUtilService.enrollPrefixedUsersInCourse(course, prefix);

        BackgroundWorkMonitor backgroundWork = new BackgroundWorkMonitor(applicationContext.getBeanFactory(), dataSource instanceof HikariDataSource hikari ? hikari : null,
                JdbcActivityRecorder.INSTANCE, TASK_HORIZON_MILLIS, Map.of());
        List<String> excludedPools = backgroundWork.excludeLongRunning(3_000, System::currentTimeMillis, Thread::sleep);
        // The server schedules one-shot startup tasks some seconds after the context starts, and the setup can hand work to other threads. All of it
        // finishes before the run, so that the first step does not count it.
        BackgroundWorkMonitor.Settlement idle = BackgroundWorkMonitor.awaitSettled(() -> backgroundWork.status(STARTUP_HORIZON_MILLIS), JdbcActivityRecorder.INSTANCE, 1_000,
                3 * STARTUP_HORIZON_MILLIS, System::currentTimeMillis, Thread::sleep);
        assertThat(idle.settled()).as("server idle before the run: %s", idle.reasons()).isTrue();

        PostgresRowCounters counters = new PostgresRowCounters(dataSource);
        boolean postgres = counters.isSupported();
        Map<String, PostgresRowCounters.TableRows> before = postgres ? counters.awaitStable(11_000, 30_000) : Map.of();

        RequestMeasurer measurer = new RequestMeasurer(request, queryInterceptor, backgroundWork);
        measurer.start();

        // Instructor: create, update and start the quiz.
        userUtilService.changeUser(instructor);
        QuizExercise draft = QuizExerciseFactory.generateQuizExercise(ZonedDateTime.now().plusDays(1), null, QuizMode.SYNCHRONIZED, course);
        draft.setTitle("Benchmark quiz " + prefix);
        draft.setDuration(DURATION_SECONDS);
        draft.setQuizQuestions(new ArrayList<>());
        for (int index = 0; index < questions; index++) {
            draft.addQuestion(kind.create(index));
        }
        MvcResult created = measurer.measure("create", 0, createRequest(draft, course), true);
        long quizId = createdQuizId(created);

        QuizExercise quiz = adapter.reload(quizId);
        quiz.setTitle(quiz.getTitle() + " (updated)");
        quiz.getQuizQuestions().getFirst().setText("Updated question text");
        measurer.measure("update", 0, multipartJson(HttpMethod.PUT, "/api/quiz/quiz-exercises/" + quizId, UpdateQuizExerciseDTO.of(quiz)), true);
        measurer.measure("start-now", 0, put("/api/quiz/quiz-exercises/" + quizId + "/start-now"), true);

        // Students: load the quiz, start the participation, save once, submit.
        quiz = adapter.reload(quizId);
        List<Map<String, Object>> definition = SemanticFingerprint.questions(quiz);
        Map<String, List<Map<String, Object>>> plannedAnswers = new TreeMap<>();
        for (int student = 1; student <= students; student++) {
            boolean keepSql = student == 1 || student == students;
            String login = prefix + "student" + student;
            userUtilService.changeUser(login);
            QuizSubmission finalAnswers = answers(quiz, student + 1);
            plannedAnswers.put(login, selections(SemanticFingerprint.answers(quiz, finalAnswers)));
            measurer.measure("load", student, get("/api/quiz/quiz-exercises/" + quizId + "/for-student"), keepSql);
            measurer.measure("start-participation", student, post("/api/quiz/quiz-exercises/" + quizId + "/start-participation"), keepSql);
            measurer.measure("save", student, liveSubmission(quizId, answers(quiz, student), false), keepSql);
            measurer.measure("submit", student, liveSubmission(quizId, finalAnswers, true), keepSql);
        }

        // The quiz ends. In production a scheduled task evaluates it 5 s after the due date (decision D17); here the test calls the same method.
        endQuiz(quizId);
        measurer.measureCall("evaluate", "QuizSubmissionService.calculateAllResults", () -> quizSubmissionService.calculateAllResults(quizId));

        // Instructor: every statistics page; each page also loads the quiz for its footer. The statistics queries are explained (decision D8).
        userUtilService.changeUser(instructor);
        List<QueryPlans.Plan> plans = new ArrayList<>();
        Set<String> explained = new HashSet<>();
        measureStatisticsPage(measurer, adapter, QuizBenchmarkAdapter.StatisticsPage.OVERVIEW, quizId, 0, postgres, plans, explained);
        measureStatisticsPage(measurer, adapter, QuizBenchmarkAdapter.StatisticsPage.POINTS, quizId, 0, postgres, plans, explained);
        for (QuizQuestion question : quiz.getQuizQuestions()) {
            measureStatisticsPage(measurer, adapter, QuizBenchmarkAdapter.StatisticsPage.QUESTION, quizId, question.getId(), postgres, plans, explained);
        }
        SemanticFingerprint.State afterEvaluation = state(adapter, transaction, quiz, quizId, plannedAnswers);

        // Instructor: re-evaluate after invalidating the first question, which changes every student's score.
        QuizExercise reEvaluated = adapter.reload(quizId);
        reEvaluated.getQuizQuestions().getFirst().setInvalid(true);
        measurer.measure("re-evaluate", 0, multipartJson(HttpMethod.PUT, "/api/quiz/quiz-exercises/" + quizId + "/re-evaluate", QuizExerciseReEvaluateDTO.of(reEvaluated)), true);

        List<JdbcActivityRecorder.Event> all = measurer.stop();
        QuizExercise afterReEvaluationQuiz = JdbcActivityRecorder.INSTANCE.withoutRecording(() -> adapter.reload(quizId));
        SemanticFingerprint.Semantics semantics = new SemanticFingerprint.Semantics(definition, afterEvaluation, SemanticFingerprint.questions(afterReEvaluationQuiz),
                state(adapter, transaction, afterReEvaluationQuiz, quizId, plannedAnswers));

        WorkflowMeasurement.RowCounterCheck rowCounters = checkRowCounters(counters, postgres, before, SqlSummary.of(all));
        List<WorkflowMeasurement.RequestMeasurement> requests = measurer.measurements();
        List<WorkflowMeasurement.StepSummary> steps = WorkflowMeasurement.StepSummary.of(requests);
        // Sorted maps only: the hash must not depend on the iteration order of a map.
        String dataset = SemanticFingerprint.sha256(request.getObjectMapper().writeValueAsBytes(new TreeMap<>(Map.of("questions", definition, "answers", plannedAnswers))));
        WorkflowMeasurement result = new WorkflowMeasurement("quiz-lifecycle", kind.fileName(), students, questions, repetition, environment(dataset), steps, rowCounters,
                semantics, plans, excludedPools, requests);
        Path file = write(result, "quiz-lifecycle-%s-s%03d-q%03d%s.json".formatted(kind.fileName(), students, questions, repetition == 1 ? "" : "-r" + repetition));

        steps.forEach(step -> log.info("Track A {} {} students {} questions: {}", kind, students, questions, step));
        log.info("Track A {} {} students {} questions: {}", kind, students, questions, rowCounters);
        log.info("Track A {} {} students {} questions: written to {}", kind, students, questions, file.toAbsolutePath());
        assertThat(requests).as("windows closed with work still in progress").allMatch(WorkflowMeasurement.RequestMeasurement::settled);
        // An excluded pool is no longer awaited, so a task it runs later could be counted in the wrong step. The file names the pool; the run does not count.
        assertThat(excludedPools).as("pools excluded from the wait").isEmpty();
    }

    private void measureStatisticsPage(RequestMeasurer measurer, QuizBenchmarkAdapter adapter, QuizBenchmarkAdapter.StatisticsPage page, long quizId, long questionId,
            boolean postgres, List<QueryPlans.Plan> plans, Set<String> explained) throws Exception {
        String step = "statistics-" + page.name().toLowerCase(Locale.ROOT);
        measureExplained(measurer, step, adapter.statisticsPage(page, quizId, questionId), true, postgres, plans, explained);
        measureExplained(measurer, "statistics-footer", get("/api/quiz/quiz-exercises/" + quizId), false, postgres, plans, explained);
    }

    @SuppressWarnings("unchecked")
    private void measureExplained(RequestMeasurer measurer, String step, MockHttpServletRequestBuilder builder, boolean keepSql, boolean postgres, List<QueryPlans.Plan> plans,
            Set<String> explained) throws Exception {
        JdbcActivityRecorder.INSTANCE.captureParameters(postgres);
        try {
            measurer.measure(step, 0, builder, keepSql);
        }
        finally {
            JdbcActivityRecorder.INSTANCE.captureParameters(false);
        }
        if (postgres) {
            plans.addAll(JdbcActivityRecorder.INSTANCE.withoutRecording(() -> {
                try (Connection connection = dataSource.getConnection()) {
                    return QueryPlans.explain(connection, step, measurer.lastRequestThreadEvents(), explained,
                            json -> (List<Map<String, Object>>) request.getObjectMapper().readValue(json, List.class));
                }
            }));
        }
    }

    /**
     * What students and instructors see, read outside the measurement: the stored answers (which must equal the submitted ones), the scores, and the
     * statistics.
     */
    private SemanticFingerprint.State state(QuizBenchmarkAdapter adapter, TransactionTemplate transaction, QuizExercise quiz, long quizId,
            Map<String, List<Map<String, Object>>> plannedAnswers) throws Exception {
        return JdbcActivityRecorder.INSTANCE.withoutRecording(() -> {
            Map<String, List<Map<String, Object>>> answers = new TreeMap<>();
            for (String login : plannedAnswers.keySet()) {
                answers.put(login, transaction.execute(status -> {
                    QuizSubmission stored = quizSubmissionRepository.findByExerciseIdAndStudentLogin(quizId, login).orElseThrow();
                    return SemanticFingerprint.answers(quiz, quizSubmissionRepository.findWithEagerSubmittedAnswersById(stored.getId()));
                }));
                assertThat(selections(answers.get(login))).as("stored answers of %s", login).isEqualTo(plannedAnswers.get(login));
            }
            Map<String, Map<String, Object>> scores;
            try (Connection connection = dataSource.getConnection()) {
                scores = SemanticFingerprint.scores(connection, quizId);
                connection.rollback();
            }
            return new SemanticFingerprint.State(answers, scores, adapter.statistics(quizId, quiz, request, transaction));
        });
    }

    /**
     * The answers without their scores, as sent.
     */
    private static List<Map<String, Object>> selections(List<Map<String, Object>> answers) {
        return answers.stream().map(answer -> (Map<String, Object>) new TreeMap<>(Map.of("question", answer.get("question"), "selection", answer.get("selection")))).toList();
    }

    /**
     * The create request as the editor sends it: the exercise as a JSON part and one file part per image of a drag-and-drop
     * question, as in {@code AbstractQuizExerciseIntegrationTest#createQuizExerciseWithFiles}.
     */
    private MockMultipartHttpServletRequestBuilder createRequest(QuizExercise quiz, Course course) throws Exception {
        MockMultipartHttpServletRequestBuilder builder = multipart(HttpMethod.POST, "/api/quiz/courses/" + course.getId() + "/quiz-exercises");
        int index = 0;
        for (QuizQuestion question : quiz.getQuizQuestions()) {
            if (question instanceof DragAndDropQuestion dragAndDrop) {
                String background = "backgroundImage" + index++ + ".jpg";
                dragAndDrop.setBackgroundFilePath(background);
                builder.file(new MockMultipartFile("files", background, MediaType.IMAGE_JPEG_VALUE, "backgroundImage".getBytes(StandardCharsets.UTF_8)));
                for (var dragItem : dragAndDrop.getDragItems()) {
                    if (dragItem.getPictureFilePath() != null) {
                        String picture = "dragItemImage" + index++ + ".png";
                        dragItem.setPictureFilePath(picture);
                        builder.file(new MockMultipartFile("files", picture, MediaType.IMAGE_PNG_VALUE, "dragItemImage".getBytes(StandardCharsets.UTF_8)));
                    }
                }
            }
        }
        builder.file(new MockMultipartFile("exercise", "", MediaType.APPLICATION_JSON_VALUE, request.getObjectMapper().writeValueAsBytes(QuizExerciseCreateDTO.of(quiz))));
        builder.contentType(MediaType.MULTIPART_FORM_DATA);
        return builder;
    }

    private MockMultipartHttpServletRequestBuilder multipartJson(HttpMethod method, String path, Object exercise) throws Exception {
        MockMultipartHttpServletRequestBuilder builder = multipart(method, path);
        builder.file(new MockMultipartFile("exercise", "", MediaType.APPLICATION_JSON_VALUE, request.getObjectMapper().writeValueAsBytes(exercise)));
        builder.contentType(MediaType.MULTIPART_FORM_DATA);
        return builder;
    }

    /**
     * The create response nests the exercise on some commits and not on others; both forms carry its id.
     */
    @SuppressWarnings("unchecked")
    private long createdQuizId(MvcResult created) throws Exception {
        Map<String, Object> body = request.getObjectMapper().readValue(created.getResponse().getContentAsByteArray(), Map.class);
        Object nested = body.get("quizExercise");
        Object id = nested instanceof Map<?, ?> exercise ? exercise.get("id") : body.get("id");
        return ((Number) id).longValue();
    }

    /**
     * The answers depend on the student and the attempt, so that saves and submits change the stored selection.
     */
    private static QuizSubmission answers(QuizExercise quiz, int variant) {
        QuizSubmission submission = new QuizSubmission();
        List<QuizQuestion> questions = quiz.getQuizQuestions();
        for (int index = 0; index < questions.size(); index++) {
            submission.addSubmittedAnswers(QuizExerciseFactory.generateSubmittedAnswerFor(questions.get(index), (variant + index) % 2 == 0));
        }
        return submission;
    }

    private MockHttpServletRequestBuilder liveSubmission(long quizId, QuizSubmission submission, boolean submit) throws Exception {
        String body = request.getObjectMapper().writeValueAsString(submission);
        return post("/api/quiz/exercises/" + quizId + "/submissions/live?submit=" + submit).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /**
     * Moves the due date into the past. A plain column update, so no commit changes question data while doing it.
     */
    private void endQuiz(long quizId) throws Exception {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement("UPDATE exercise SET due_date = ? WHERE id = ?")) {
            statement.setTimestamp(1, Timestamp.from(ZonedDateTime.now().minusMinutes(1).toInstant()));
            statement.setLong(2, quizId);
            statement.executeUpdate();
            connection.commit();
        }
    }

    private WorkflowMeasurement.RowCounterCheck checkRowCounters(PostgresRowCounters counters, boolean postgres, Map<String, PostgresRowCounters.TableRows> before,
            SqlSummary jdbcTotal) throws Exception {
        var jdbc = new PostgresRowCounters.TableRows(jdbcTotal.rowsInserted(), jdbcTotal.rowsUpdated(), jdbcTotal.rowsDeleted());
        if (!postgres) {
            return new WorkflowMeasurement.RowCounterCheck("unavailable", false, jdbc, null, false, 0, Map.of());
        }
        long start = System.currentTimeMillis();
        Map<String, PostgresRowCounters.TableRows> delta = PostgresRowCounters.delta(before, counters.snapshot());
        while (!PostgresRowCounters.total(delta).equals(jdbc) && System.currentTimeMillis() - start < 20_000) {
            Thread.sleep(100);
            delta = PostgresRowCounters.delta(before, counters.snapshot());
        }
        long waited = System.currentTimeMillis() - start;
        PostgresRowCounters.TableRows database = PostgresRowCounters.total(delta);
        return new WorkflowMeasurement.RowCounterCheck("pg_stat_user_tables", true, jdbc, database, database.equals(jdbc), waited, delta);
    }

    private WorkflowMeasurement.Environment environment(String datasetFingerprint) throws Exception {
        String product;
        String version;
        try (Connection connection = dataSource.getConnection()) {
            product = connection.getMetaData().getDatabaseProductName();
            version = connection.getMetaData().getDatabaseProductVersion();
        }
        List<Path> sources;
        try (Stream<Path> files = Files.list(BENCHMARK_SOURCES)) {
            sources = files.filter(file -> file.toString().endsWith(".java")).sorted().toList();
        }
        StringBuilder shared = new StringBuilder();
        for (Path source : sources) {
            String name = source.getFileName().toString();
            // The unit tests of the helpers exist only on the main benchmark branch; they do not take part in a measurement.
            boolean helperTest = name.endsWith("Test.java") && !name.equals(getClass().getSimpleName() + ".java");
            if (!name.equals(ADAPTER_FILE) && !helperTest) {
                shared.append(name).append('\n').append(Files.readString(source)).append('\n');
            }
        }
        String toolRevision = SemanticFingerprint.sha256(shared.toString());
        String adapterRevision = SemanticFingerprint.sha256(Files.readString(BENCHMARK_SOURCES.resolve(ADAPTER_FILE)));
        boolean dirty = !git("status", "--porcelain", "--", BENCHMARK_SOURCES.toString()).isBlank();
        return new WorkflowMeasurement.Environment(measuredCommit(), git("rev-parse", "HEAD"), dirty, toolRevision, adapterRevision, datasetFingerprint, product, version,
                System.getProperty("java.version"), ZonedDateTime.now().toString());
    }

    /**
     * The benchmark branch carries only tooling on top of a {@code develop} commit; that commit is what is measured.
     */
    private static String measuredCommit() throws Exception {
        String base = git("merge-base", "HEAD", "origin/develop");
        return base.isBlank() ? git("rev-parse", "HEAD") : base;
    }

    private static String git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return process.waitFor() == 0 ? output : "";
    }

    private Path write(WorkflowMeasurement result, String fileName) throws Exception {
        String commit = result.environment().commit();
        Path directory = Path.of("build", "benchmark", "track-a", commit.substring(0, Math.min(11, commit.length())));
        Files.createDirectories(directory);
        Path file = directory.resolve(fileName);
        Files.writeString(file, request.getObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(result));
        return file;
    }
}
