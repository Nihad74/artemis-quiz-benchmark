package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import de.tum.cit.aet.artemis.core.util.RequestUtilService;
import de.tum.cit.aet.artemis.quiz.domain.QuizExercise;
import de.tum.cit.aet.artemis.quiz.domain.QuizQuestion;
import de.tum.cit.aet.artemis.quiz.test_repository.QuizExerciseTestRepository;

/**
 * Commit adapter: everything the Track A scenario does differently on each compared commit. This file is the only benchmark file
 * that may differ between the benchmark branches; the scenario itself stays identical.
 * <p>
 * This version is for the JSON candidate (on-demand statistics, one endpoint per statistics page).
 */
final class QuizBenchmarkAdapter {

    /**
     * The statistics pages an instructor opens. Each page also renders the statistics footer, which loads the quiz exercise.
     */
    enum StatisticsPage {
        OVERVIEW, POINTS, QUESTION
    }

    private final QuizExerciseTestRepository quizExerciseTestRepository;

    QuizBenchmarkAdapter(QuizExerciseTestRepository quizExerciseTestRepository) {
        this.quizExerciseTestRepository = quizExerciseTestRepository;
    }

    /**
     * Loads the quiz exercise with everything the request DTOs and the answer generator need.
     *
     * @param quizExerciseId the quiz exercise
     * @return the quiz exercise with questions, categories and batches
     */
    QuizExercise reload(long quizExerciseId) {
        return quizExerciseTestRepository.findOneWithQuestionsAndCategoriesAndBatches(quizExerciseId);
    }

    /**
     * The request the client sends to fill a statistics page (not the footer).
     *
     * @param page           the page
     * @param quizExerciseId the quiz exercise
     * @param questionId     the question of a question page, otherwise ignored
     * @return the request
     */
    MockHttpServletRequestBuilder statisticsPage(StatisticsPage page, long quizExerciseId, long questionId) {
        String base = "/api/quiz/quiz-exercises/" + quizExerciseId + "/statistics/";
        return switch (page) {
            case OVERVIEW -> get(base + "overview");
            case POINTS -> get(base + "points");
            case QUESTION -> get(base + "questions/" + questionId);
        };
    }

    /**
     * The statistics an instructor sees, normalized for decision D19. On this commit they are computed on demand by the statistics endpoints, so they are
     * read from the points page and from every question page. Called outside the measurement, as an instructor, outside a transaction.
     *
     * @param quizExerciseId the quiz exercise
     * @param quiz           the quiz with its questions, for the content keys of the components
     * @param request        sends the requests
     * @param transaction    not needed on this commit
     * @return the normalized statistics
     * @throws Exception if a request fails
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> statistics(long quizExerciseId, QuizExercise quiz, RequestUtilService request, TransactionTemplate transaction) throws Exception {
        String base = "/api/quiz/quiz-exercises/" + quizExerciseId + "/statistics/";
        SemanticFingerprint.StatisticsBuilder builder = new SemanticFingerprint.StatisticsBuilder();

        Map<String, Object> points = (Map<String, Object>) request.get(base + "points", HttpStatus.OK, Map.class).get("quizPointStatistic");
        builder.participants(integer(points.get("participantsRated")), integer(points.get("participantsUnrated")));
        for (Map<String, Object> counter : (List<Map<String, Object>>) points.getOrDefault("pointCounters", List.of())) {
            builder.points(((Number) counter.get("points")).doubleValue(), integer(counter.get("ratedCounter")), integer(counter.get("unRatedCounter")));
        }

        List<QuizQuestion> questions = quiz.getQuizQuestions();
        for (int index = 0; index < questions.size(); index++) {
            QuizQuestion question = questions.get(index);
            SemanticFingerprint.ComponentKeys keys = SemanticFingerprint.componentKeys(question);
            Map<String, Object> statistic = (Map<String, Object>) request.get(base + "questions/" + question.getId(), HttpStatus.OK, Map.class).get("quizQuestionStatistic");
            builder.question(index, integer(statistic.get("participantsRated")), integer(statistic.get("participantsUnrated")), integer(statistic.get("ratedCorrectCounter")),
                    integer(statistic.get("unRatedCorrectCounter")));
            for (Map<String, Object> counter : (List<Map<String, Object>>) statistic.getOrDefault("answerCounters", List.of())) {
                builder.counter(index, keys.option(id(counter.get("answerId"))), integer(counter.get("ratedCounter")), integer(counter.get("unRatedCounter")));
            }
            for (Map<String, Object> counter : (List<Map<String, Object>>) statistic.getOrDefault("dropLocationCounters", List.of())) {
                builder.counter(index, keys.drop(id(counter.get("dropLocationId"))), integer(counter.get("ratedCounter")), integer(counter.get("unRatedCounter")));
            }
            for (Map<String, Object> counter : (List<Map<String, Object>>) statistic.getOrDefault("shortAnswerSpotCounters", List.of())) {
                builder.counter(index, keys.spot(id(counter.get("spotId"))), integer(counter.get("ratedCounter")), integer(counter.get("unRatedCounter")));
            }
        }
        return builder.build();
    }

    private static Long id(Object value) {
        return ((Number) value).longValue();
    }

    private static Integer integer(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }
}
