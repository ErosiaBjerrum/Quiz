package bybjerrum.service;

import bybjerrum.dao.QuestionHistoryDAO.Entry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static bybjerrum.service.PersonalizedQuestionSelection.groupLoad;
import static bybjerrum.service.PersonalizedQuestionSelection.individualLoad;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PersonalizedQuestionSelectionTest {
    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final double DELTA = 1e-10;

    @Test
    void individualLoadHalvesEveryThirtyDaysAndUsesFractionalDays() {
        assertEquals(100, individualLoad(history(0, 1), NOW), DELTA);
        assertEquals(50, individualLoad(history(30, 1), NOW), DELTA);
        assertEquals(25, individualLoad(history(60, 1), NOW), DELTA);
        assertEquals(69.89849670895096, individualLoad(
                new Entry(1L, NOW.minus(Duration.ofDays(15).plusHours(12)), 1L), NOW), DELTA);
    }

    @Test
    void moreViewsIncreaseLoadWithoutACap() {
        assertEquals(175, individualLoad(history(0, 2), NOW), DELTA);
        assertEquals(250, individualLoad(history(0, 3), NOW), DELTA);
        assertEquals(125, individualLoad(history(30, 3), NOW), DELTA);
        assertEquals(162.5, groupLoad(List.of(history(0, 4)), 1, NOW), DELTA);
    }

    @Test
    void singlePlayerGroupLoadIsHalfTheIndividualLoad() {
        assertEquals(0, groupLoad(List.of(), 1, NOW));
        assertEquals(50, groupLoad(List.of(history(0, 1)), 1, NOW), DELTA);
        assertEquals(25, groupLoad(List.of(history(30, 1)), 1, NOW), DELTA);
    }

    @Test
    void usesMaximumAverageAndSpreadAndIncludesZeroForMissingHistory() {
        var recent = history(0, 1);
        var older = history(30, 1);
        assertEquals(70, groupLoad(List.of(recent, older), 2, NOW), DELTA);
        assertEquals(90, groupLoad(List.of(recent, older), 3, NOW), DELTA);
        assertEquals(0, groupLoad(List.of(), 3, NOW));
    }

    @Test
    void givesEqualParticipantsEqualWeightAndPenalizesDifferentConditions() {
        var mostSeen = history(0, 3);
        var oldest = history(60, 1);
        var once = history(0, 1);
        assertEquals(50, groupLoad(List.of(once, once, once), 3, NOW), DELTA);
        double mixedLoad = groupLoad(List.of(mostSeen, oldest, once), 3, NOW);
        assertEquals(212.5, mixedLoad, DELTA);
        assertEquals(mixedLoad, groupLoad(List.of(once, oldest, mostSeen), 3, NOW));
    }

    private static Entry history(long daysAgo, long views) {
        return new Entry(1L, NOW.minus(Duration.ofDays(daysAgo)), views);
    }
}
