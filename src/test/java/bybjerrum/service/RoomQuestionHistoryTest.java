package bybjerrum.service;

import bybjerrum.entity.Question;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RoomQuestionHistoryTest {
    @Test
    void prioritizesUnseenThenFewestViewsThenOldestViewAcrossVersions() {
        var old = question(1);
        var recent = question(2);
        var frequent = question(3);
        var unseen = question(4);
        var edited = question(5);
        edited.setOriginalId(1L);
        var history = new RoomQuestionHistory(List.of(old.historyId(), frequent.historyId(), recent.historyId(), frequent.historyId()));
        var candidates = List.of(frequent, edited, unseen, recent);

        assertEquals(List.of(unseen), history.unseen(candidates));
        assertEquals(List.of(edited, recent, frequent), history.repetitions(candidates, 3));
        assertEquals(List.of(edited), history.repetitions(candidates, 1));
    }

    private Question question(long id) {
        var question = new Question();
        question.setId(id);
        return question;
    }
}
