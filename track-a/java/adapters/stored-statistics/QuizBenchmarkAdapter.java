package de.tum.cit.aet.artemis.quiz.benchmark;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.List;
import java.util.Map;

import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import de.tum.cit.aet.artemis.core.util.RequestUtilService;
import de.tum.cit.aet.artemis.quiz.domain.AnswerCounter;
import de.tum.cit.aet.artemis.quiz.domain.DragAndDropQuestionStatistic;
import de.tum.cit.aet.artemis.quiz.domain.DropLocationCounter;
import de.tum.cit.aet.artemis.quiz.domain.MultipleChoiceQuestionStatistic;
import de.tum.cit.aet.artemis.quiz.domain.PointCounter;
import de.tum.cit.aet.artemis.quiz.domain.QuizExercise;
import de.tum.cit.aet.artemis.quiz.domain.QuizPointStatistic;
import de.tum.cit.aet.artemis.quiz.domain.QuizQuestion;
import de.tum.cit.aet.artemis.quiz.domain.QuizQuestionStatistic;
import de.tum.cit.aet.artemis.quiz.domain.ShortAnswerQuestionStatistic;
import de.tum.cit.aet.artemis.quiz.domain.ShortAnswerSpotCounter;
import de.tum.cit.aet.artemis.quiz.test_repository.QuizExerciseTestRepository;

/**
 * Commit adapter: everything the Track A scenario does differently on each compared commit. This file is the only benchmark file
 * that may differ between the benchmark branches; the scenario itself stays identical.
 * <p>
 * This version is for the commits from {@code f3463b75408} to {@code c136826e299}: statistics are still stored and carried by the quiz
 * exercise, but their counters are JSON values that reference the answer option, drop location, or spot by id. Every statistics page of
 * the client loads them with {@code GET /api/quiz/quiz-exercises/{id}} ({@code quizExerciseService.find} in {@code quiz-statistic},
 * {@code quiz-point-statistic} and {@code question-statistic}).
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
     * @return the quiz exercise with questions and statistics
     */
    QuizExercise reload(long quizExerciseId) {
        return quizExerciseTestRepository.findOneWithQuestionsAndStatistics(quizExerciseId);
    }

    /**
     * The request the client sends to fill a statistics page (not the footer). On this commit all pages load the quiz exercise.
     *
     * @param page           the page
     * @param quizExerciseId the quiz exercise
     * @param questionId     the question of a question page, otherwise ignored
     * @return the request
     */
    MockHttpServletRequestBuilder statisticsPage(StatisticsPage page, long quizExerciseId, long questionId) {
        return get("/api/quiz/quiz-exercises/" + quizExerciseId);
    }

    /**
     * The statistics an instructor sees, normalized for decision D19. On this commit they are the stored statistic entities, read in a transaction
     * outside the measurement.
     *
     * @param quizExerciseId the quiz exercise
     * @param quiz           the quiz with its questions, for the content keys of the components
     * @param request        not needed on this commit
     * @param transaction    the read-only transaction for the lazy counters
     * @return the normalized statistics
     */
    Map<String, Object> statistics(long quizExerciseId, QuizExercise quiz, RequestUtilService request, TransactionTemplate transaction) {
        return transaction.execute(status -> {
            QuizExercise stored = quizExerciseTestRepository.findOneWithQuestionsAndStatistics(quizExerciseId);
            SemanticFingerprint.StatisticsBuilder builder = new SemanticFingerprint.StatisticsBuilder();
            QuizPointStatistic points = stored.getQuizPointStatistic();
            builder.participants(points.getParticipantsRated(), points.getParticipantsUnrated());
            for (PointCounter counter : points.getPointCounters()) {
                builder.points(counter.getPoints(), counter.getRatedCounter(), counter.getUnRatedCounter());
            }
            List<QuizQuestion> questions = stored.getQuizQuestions();
            for (QuizQuestion question : questions) {
                int index = SemanticFingerprint.indexOf(quiz.getQuizQuestions(), question.getId());
                SemanticFingerprint.ComponentKeys keys = SemanticFingerprint.componentKeys(question);
                QuizQuestionStatistic statistic = question.getQuizQuestionStatistic();
                builder.question(index, statistic.getParticipantsRated(), statistic.getParticipantsUnrated(), statistic.getRatedCorrectCounter(),
                        statistic.getUnRatedCorrectCounter());
                switch (statistic) {
                    case MultipleChoiceQuestionStatistic multipleChoice -> {
                        for (AnswerCounter counter : multipleChoice.getAnswerCounters()) {
                            builder.counter(index, keys.option(counter.getAnswerId()), counter.getRatedCounter(), counter.getUnRatedCounter());
                        }
                    }
                    case DragAndDropQuestionStatistic dragAndDrop -> {
                        for (DropLocationCounter counter : dragAndDrop.getDropLocationCounters()) {
                            builder.counter(index, keys.drop(counter.getDropLocationId()), counter.getRatedCounter(), counter.getUnRatedCounter());
                        }
                    }
                    case ShortAnswerQuestionStatistic shortAnswer -> {
                        for (ShortAnswerSpotCounter counter : shortAnswer.getShortAnswerSpotCounters()) {
                            builder.counter(index, keys.spot(counter.getSpotId()), counter.getRatedCounter(), counter.getUnRatedCounter());
                        }
                    }
                    default -> throw new IllegalStateException("Unknown statistic " + statistic.getClass());
                }
            }
            return builder.build();
        });
    }
}
