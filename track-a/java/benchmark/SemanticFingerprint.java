package de.tum.cit.aet.artemis.quiz.benchmark;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import de.tum.cit.aet.artemis.quiz.domain.AnswerOption;
import de.tum.cit.aet.artemis.quiz.domain.DragAndDropMapping;
import de.tum.cit.aet.artemis.quiz.domain.DragAndDropQuestion;
import de.tum.cit.aet.artemis.quiz.domain.DragAndDropSubmittedAnswer;
import de.tum.cit.aet.artemis.quiz.domain.DragItem;
import de.tum.cit.aet.artemis.quiz.domain.DropLocation;
import de.tum.cit.aet.artemis.quiz.domain.MultipleChoiceQuestion;
import de.tum.cit.aet.artemis.quiz.domain.MultipleChoiceSubmittedAnswer;
import de.tum.cit.aet.artemis.quiz.domain.QuizExercise;
import de.tum.cit.aet.artemis.quiz.domain.QuizQuestion;
import de.tum.cit.aet.artemis.quiz.domain.QuizSubmission;
import de.tum.cit.aet.artemis.quiz.domain.ShortAnswerQuestion;
import de.tum.cit.aet.artemis.quiz.domain.ShortAnswerSubmittedAnswer;
import de.tum.cit.aet.artemis.quiz.domain.ShortAnswerSubmittedText;
import de.tum.cit.aet.artemis.quiz.domain.SubmittedAnswer;

/**
 * Decision D19: what both compared commits must agree on before their counts are compared. A commit that is faster because it computes a
 * different result must invalidate the comparison.
 * <p>
 * Everything is normalized to content, not to database ids or list order, because ids and the order of components can legitimately differ
 * between the relational and the JSON storage: a question is identified by its position in the quiz, an answer option by its text, a drop
 * location by its position, a drag item by its text (or, for a picture, by the drop location it belongs to), a spot by its number and a
 * solution by its text. Numbers are rounded to six decimals, so the order of floating point additions cannot cause a difference.
 */
public final class SemanticFingerprint {

    /**
     * The semantic result of one run.
     *
     * @param questions            the quiz definition after create and update
     * @param afterEvaluation      answers, scores and statistics after the evaluation
     * @param reEvaluatedQuestions the quiz definition after the re-evaluation
     * @param afterReEvaluation    answers, scores and statistics after the re-evaluation
     */
    public record Semantics(List<Map<String, Object>> questions, State afterEvaluation, List<Map<String, Object>> reEvaluatedQuestions, State afterReEvaluation) {
    }

    /**
     * The state that students and instructors see at one point of the lifecycle.
     *
     * @param answers    the stored answers per student login
     * @param scores     the scores per student login
     * @param statistics the statistics an instructor sees
     */
    public record State(Map<String, List<Map<String, Object>>> answers, Map<String, Map<String, Object>> scores, Map<String, Object> statistics) {
    }

    private SemanticFingerprint() {
    }

    /**
     * @param quiz the quiz with its questions
     * @return one entry per question in quiz order: type, texts, points, scoring, validity, components and correct mappings
     */
    public static List<Map<String, Object>> questions(QuizExercise quiz) {
        List<Map<String, Object>> questions = new ArrayList<>();
        for (QuizQuestion question : quiz.getQuizQuestions()) {
            Map<String, Object> entry = new TreeMap<>();
            entry.put("type", question.getClass().getSimpleName());
            entry.put("title", question.getTitle());
            entry.put("text", question.getText());
            entry.put("points", round(question.getPoints()));
            entry.put("scoringType", String.valueOf(question.getScoringType()));
            entry.put("invalid", Boolean.TRUE.equals(question.isInvalid()));
            ComponentKeys keys = componentKeys(question);
            List<String> components = new ArrayList<>();
            List<String> correctMappings = new ArrayList<>();
            switch (question) {
                case MultipleChoiceQuestion multipleChoice -> multipleChoice.getAnswerOptions()
                        .forEach(option -> components.add(keys.option(option.getId()) + " correct=" + option.isIsCorrect() + flag(option.isInvalid())));
                case DragAndDropQuestion dragAndDrop -> {
                    dragAndDrop.getDropLocations().forEach(location -> components.add(keys.drop(location.getId()) + flag(location.isInvalid())));
                    dragAndDrop.getDragItems().forEach(item -> components.add(keys.item(item.getId()) + flag(item.isInvalid())));
                    dragAndDrop.getCorrectMappings()
                            .forEach(mapping -> correctMappings.add(keys.item(mapping.getDragItem().getId()) + "->" + keys.drop(mapping.getDropLocation().getId())));
                }
                case ShortAnswerQuestion shortAnswer -> {
                    shortAnswer.getSpots().forEach(spot -> components.add(keys.spot(spot.getId()) + " width=" + spot.getWidth() + flag(spot.isInvalid())));
                    shortAnswer.getSolutions().forEach(solution -> components.add(keys.solution(solution.getId()) + flag(solution.isInvalid())));
                    shortAnswer.getCorrectMappings()
                            .forEach(mapping -> correctMappings.add(keys.spot(mapping.getSpot().getId()) + "->" + keys.solution(mapping.getSolution().getId())));
                }
                default -> throw new IllegalArgumentException("Unknown question type " + question.getClass());
            }
            entry.put("components", sorted(components));
            entry.put("correctMappings", sorted(correctMappings));
            questions.add(entry);
        }
        return questions;
    }

    /**
     * The content keys of the components of one question, per component type: ids are unique only within a type (on the relational commit each type
     * is a table with its own id sequence), so a drop location and a drag item can share an id.
     *
     * @param options   answer option id to key
     * @param drops     drop location id to key
     * @param items     drag item id to key
     * @param spots     spot id to key
     * @param solutions solution id to key
     */
    public record ComponentKeys(Map<Long, String> options, Map<Long, String> drops, Map<Long, String> items, Map<Long, String> spots, Map<Long, String> solutions) {

        public String option(Long id) {
            return known(options, id, "option");
        }

        public String drop(Long id) {
            return known(drops, id, "drop location");
        }

        public String item(Long id) {
            return known(items, id, "drag item");
        }

        public String spot(Long id) {
            return known(spots, id, "spot");
        }

        public String solution(Long id) {
            return known(solutions, id, "solution");
        }

        private static String known(Map<Long, String> keys, Long id, String type) {
            String key = keys.get(id);
            if (key == null) {
                throw new IllegalArgumentException("Unknown " + type + " " + id);
            }
            return key;
        }
    }

    /**
     * @param question the question
     * @return the content key of every component of the question
     */
    public static ComponentKeys componentKeys(QuizQuestion question) {
        ComponentKeys keys = new ComponentKeys(new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), new TreeMap<>());
        switch (question) {
            case MultipleChoiceQuestion multipleChoice -> multipleChoice.getAnswerOptions().forEach(option -> keys.options().put(option.getId(), "option:" + option.getText()));
            case DragAndDropQuestion dragAndDrop -> {
                for (DropLocation location : dragAndDrop.getDropLocations()) {
                    keys.drops().put(location.getId(), "drop:" + round(location.getPosX()) + "," + round(location.getPosY()));
                }
                for (DragItem item : dragAndDrop.getDragItems()) {
                    String target = dragAndDrop.getCorrectMappings().stream().filter(mapping -> Objects.equals(mapping.getDragItem().getId(), item.getId()))
                            .map(mapping -> keys.drop(mapping.getDropLocation().getId())).sorted().findFirst().orElse("none");
                    keys.items().put(item.getId(), item.getText() != null ? "item:" + item.getText() : "item:picture@" + target);
                }
            }
            case ShortAnswerQuestion shortAnswer -> {
                shortAnswer.getSpots().forEach(spot -> keys.spots().put(spot.getId(), "spot:" + spot.getSpotNr()));
                shortAnswer.getSolutions().forEach(solution -> keys.solutions().put(solution.getId(), "solution:" + solution.getText()));
            }
            default -> throw new IllegalArgumentException("Unknown question type " + question.getClass());
        }
        return keys;
    }

    /**
     * @param quiz       the quiz the submission belongs to, with its questions
     * @param submission the submission with its answers
     * @return one entry per answer, ordered by question position: the selection as content keys, and the score of the answer if it has one
     */
    public static List<Map<String, Object>> answers(QuizExercise quiz, QuizSubmission submission) {
        List<QuizQuestion> questions = quiz.getQuizQuestions();
        List<Map<String, Object>> answers = new ArrayList<>();
        for (SubmittedAnswer answer : submission.getSubmittedAnswers()) {
            int index = indexOf(questions, answer.getQuizQuestion().getId());
            ComponentKeys keys = componentKeys(questions.get(index));
            List<String> selection = new ArrayList<>();
            switch (answer) {
                case MultipleChoiceSubmittedAnswer multipleChoice -> {
                    for (AnswerOption option : multipleChoice.getSelectedOptions()) {
                        selection.add(keys.option(option.getId()));
                    }
                }
                case DragAndDropSubmittedAnswer dragAndDrop -> {
                    for (DragAndDropMapping mapping : dragAndDrop.getMappings()) {
                        selection.add(keys.item(mapping.getDragItem().getId()) + "->" + keys.drop(mapping.getDropLocation().getId()));
                    }
                }
                case ShortAnswerSubmittedAnswer shortAnswer -> {
                    for (ShortAnswerSubmittedText text : shortAnswer.getSubmittedTexts()) {
                        selection.add(keys.spot(text.getSpot().getId()) + "=" + text.getText());
                    }
                }
                default -> throw new IllegalArgumentException("Unknown answer type " + answer.getClass());
            }
            Map<String, Object> entry = new TreeMap<>();
            entry.put("question", index);
            entry.put("selection", sorted(selection));
            if (answer.getScoreInPoints() != null) {
                entry.put("scoreInPoints", round(answer.getScoreInPoints()));
            }
            answers.add(entry);
        }
        answers.sort((first, second) -> Integer.compare((Integer) first.get("question"), (Integer) second.get("question")));
        return answers;
    }

    /**
     * The scores a student sees, read with plain SQL that is the same on every compared commit: the latest rated result of the participation and the
     * score of the submission.
     *
     * @param connection     a connection outside the measurement
     * @param quizExerciseId the quiz exercise
     * @return per student login: result score, submission score in points, number of results
     * @throws Exception if the query fails
     */
    public static Map<String, Map<String, Object>> scores(Connection connection, long quizExerciseId) throws Exception {
        String sql = """
                SELECT u.login, r.id, r.score, r.rated, s.score_in_points
                FROM result r
                JOIN submission s ON r.submission_id = s.id
                JOIN participation p ON s.participation_id = p.id
                JOIN jhi_user u ON p.student_id = u.id
                WHERE p.exercise_id = ?
                ORDER BY u.login, r.id
                """;
        Map<String, Map<String, Object>> scores = new TreeMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, quizExerciseId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> score = scores.computeIfAbsent(rows.getString(1), login -> new TreeMap<>(Map.of("results", 0)));
                    score.put("results", (Integer) score.get("results") + 1);
                    if (rows.getBoolean(4)) {
                        score.put("ratedResultScore", round(rows.getDouble(3)));
                    }
                    double submissionScore = rows.getDouble(5);
                    score.put("submissionScoreInPoints", rows.wasNull() ? null : round(submissionScore));
                }
            }
        }
        return scores;
    }

    /**
     * Builds the normalized statistics from the counters of either commit.
     */
    public static final class StatisticsBuilder {

        private final Map<String, Object> root = new TreeMap<>();

        private final Map<String, List<Integer>> points = new TreeMap<>();

        private final Map<Integer, Map<String, Object>> questions = new TreeMap<>();

        /**
         * @param rated   participants with a rated result
         * @param unrated participants with an unrated result
         * @return this builder
         */
        public StatisticsBuilder participants(Integer rated, Integer unrated) {
            root.put("participantsRated", zero(rated));
            root.put("participantsUnrated", zero(unrated));
            return this;
        }

        /**
         * Adds a point bucket; buckets without participants are left out, because one commit lists every possible bucket and the other only the
         * occupied ones.
         *
         * @param value   the points
         * @param rated   rated participants with these points
         * @param unrated unrated participants with these points
         * @return this builder
         */
        public StatisticsBuilder points(double value, Integer rated, Integer unrated) {
            if (zero(rated) != 0 || zero(unrated) != 0) {
                points.put(String.valueOf(round(value)), List.of(zero(rated), zero(unrated)));
            }
            return this;
        }

        /**
         * @param index          the question position
         * @param rated          participants with a rated result
         * @param unrated        participants with an unrated result
         * @param ratedCorrect   rated participants who answered correctly
         * @param unratedCorrect unrated participants who answered correctly
         * @return this builder
         */
        public StatisticsBuilder question(int index, Integer rated, Integer unrated, Integer ratedCorrect, Integer unratedCorrect) {
            Map<String, Object> question = questions.computeIfAbsent(index, key -> new TreeMap<>(Map.of("counters", new TreeMap<String, List<Integer>>())));
            question.put("participantsRated", zero(rated));
            question.put("participantsUnrated", zero(unrated));
            question.put("ratedCorrect", zero(ratedCorrect));
            question.put("unratedCorrect", zero(unratedCorrect));
            return this;
        }

        /**
         * Adds the counter of an answer option, drop location or spot; counters without participants are left out.
         *
         * @param index   the question position
         * @param key     the content key of the component
         * @param rated   rated participants who chose it correctly
         * @param unrated unrated participants who chose it correctly
         * @return this builder
         */
        @SuppressWarnings("unchecked")
        public StatisticsBuilder counter(int index, String key, Integer rated, Integer unrated) {
            if (zero(rated) != 0 || zero(unrated) != 0) {
                Map<String, Object> question = questions.computeIfAbsent(index, ignored -> new TreeMap<>(Map.of("counters", new TreeMap<String, List<Integer>>())));
                ((Map<String, List<Integer>>) question.get("counters")).put(key, List.of(zero(rated), zero(unrated)));
            }
            return this;
        }

        /**
         * @return the normalized statistics
         */
        public Map<String, Object> build() {
            Map<String, Object> result = new TreeMap<>(root);
            result.put("points", points);
            Map<String, Object> byQuestion = new TreeMap<>();
            questions.forEach((index, question) -> byQuestion.put(String.format("%03d", index), question));
            result.put("questions", byQuestion);
            return result;
        }

        private static int zero(Integer value) {
            return value == null ? 0 : value;
        }
    }

    /**
     * @param bytes serialized content
     * @return its SHA-256 as hex
     * @throws Exception if SHA-256 is unavailable
     */
    public static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * @param text text content
     * @return its SHA-256 as hex
     * @throws Exception if SHA-256 is unavailable
     */
    public static String sha256(String text) throws Exception {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @param questions      the questions of the quiz
     * @param quizQuestionId a question id
     * @return the position of the question
     */
    public static int indexOf(List<QuizQuestion> questions, Long quizQuestionId) {
        for (int index = 0; index < questions.size(); index++) {
            if (Objects.equals(questions.get(index).getId(), quizQuestionId)) {
                return index;
            }
        }
        throw new IllegalArgumentException("Question " + quizQuestionId + " is not part of the quiz");
    }

    private static String flag(Boolean invalid) {
        return Boolean.TRUE.equals(invalid) ? " invalid" : "";
    }

    private static List<String> sorted(List<String> values) {
        return values.stream().sorted().toList();
    }

    static double round(Double value) {
        return value == null ? 0 : Math.round(value * 1_000_000d) / 1_000_000d;
    }
}
