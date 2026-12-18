package bybjerrum.service;

import bybjerrum.entity.Question;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class RoomQuestionHistory {
    private record Seen(int count, int lastPosition) {}
    private final Map<Long, Seen> seen = new HashMap<>();

    RoomQuestionHistory(List<Long> previousQuestionIds) {
        for (int position = 0; position < previousQuestionIds.size(); position++) {
            long id = previousQuestionIds.get(position);
            Seen previous = seen.get(id);
            seen.put(id, new Seen(previous == null ? 1 : previous.count() + 1, position));
        }
    }

    List<Question> unseen(List<Question> candidates) {
        return candidates.stream().filter(question -> !seen.containsKey(question.historyId())).toList();
    }

    List<Question> repetitions(List<Question> candidates, int amount) {
        Comparator<Seen> priority = Comparator.comparingInt(Seen::count).thenComparingInt(Seen::lastPosition);
        return candidates.stream().filter(question -> seen.containsKey(question.historyId()))
                .sorted(Comparator.comparing(question -> seen.get(question.historyId()), priority))
                .limit(amount).toList();
    }
}
