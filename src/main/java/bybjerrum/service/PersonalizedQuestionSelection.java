package bybjerrum.service;

import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuestionHistoryDAO.Entry;
import bybjerrum.entity.Question;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toSet;

@RequiredArgsConstructor
public class PersonalizedQuestionSelection {
    private static final double BASE_LOAD = 100;
    private static final double DECAY_FACTOR = 0.5;
    private static final double HALF_LIFE_DAYS = 30;
    private static final double REPEAT_WEIGHT = 0.75;
    private static final double MAX_WEIGHT = 0.30;
    private static final double AVERAGE_WEIGHT = 0.20;
    private static final double SPREAD_WEIGHT = 0.50;
    private static final long SECONDS_PER_DAY = Duration.ofDays(1).toSeconds();

    private final QuestionHistoryDAO historyDAO;
    private final Clock clock;

    public List<Question> select(List<Question> candidates, int amount, List<Long> participantUserIds) {
        return select(candidates, amount, participantUserIds, historyDAO::findForSelection);
    }

    List<Question> select(List<Question> candidates, int amount, List<Long> participantUserIds, EntityManager em) {
        return select(candidates, amount, participantUserIds,
                (users, questions) -> historyDAO.findForSelection(em, users, questions));
    }

    private List<Question> select(List<Question> candidates, int amount, List<Long> participantUserIds,
                                  BiFunction<Set<Long>, Set<Long>, List<Entry>> findHistory) {
        var userIds = participantUserIds.stream().filter(Objects::nonNull).collect(toSet());
        if (userIds.isEmpty() || candidates.isEmpty()) {
            return QuestionSelection.balanced(candidates, amount);
        }

        Instant referenceTime = clock.instant();
        var questionIds = candidates.stream().map(Question::historyId).collect(toSet());
        var historyByQuestion = findHistory.apply(userIds, questionIds).stream()
                .collect(groupingBy(Entry::questionId));

        var priorities = new HashMap<Question, QuestionSelection.Priority>();
        for (Question question : candidates) {
            var history = historyByQuestion.getOrDefault(question.historyId(), List.of());
            priorities.put(question, new QuestionSelection.Priority(
                    !history.isEmpty(), groupLoad(history, userIds.size(), referenceTime)));
        }
        return QuestionSelection.balanced(candidates, amount, priorities);
    }

    static double individualLoad(Entry history, Instant referenceTime) {
        Duration elapsed = Duration.between(history.lastSeenAt(), referenceTime);
        double days = Math.max(0, (elapsed.getSeconds() + elapsed.getNano() / 1e9) / SECONDS_PER_DAY);
        double repeatFactor = 1 + REPEAT_WEIGHT * (history.viewCount() - 1);
        return BASE_LOAD * Math.pow(DECAY_FACTOR, days / HALF_LIFE_DAYS) * repeatFactor;
    }

    static double groupLoad(List<Entry> history, int accountCount, Instant referenceTime) {
        if (history.isEmpty()) return 0;

        // Sum in the same order regardless of participant or database row order.
        double[] loads = history.stream().mapToDouble(entry -> individualLoad(entry, referenceTime)).sorted().toArray();
        double min = history.size() < accountCount ? 0 : loads[0];
        double max = loads[loads.length - 1];
        double sum = Arrays.stream(loads).sum();
        return MAX_WEIGHT * max + AVERAGE_WEIGHT * (sum / accountCount) + SPREAD_WEIGHT * (max - min);
    }
}
