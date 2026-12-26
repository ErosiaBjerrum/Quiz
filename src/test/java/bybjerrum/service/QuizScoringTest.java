package bybjerrum.service;

import bybjerrum.entity.Difficulty;
import org.junit.jupiter.api.Test;

import static bybjerrum.service.QuizService.calculatePoints;
import static org.junit.jupiter.api.Assertions.assertEquals;

class QuizScoringTest {
    @Test
    void speedBonusUsesTheFiveDifficultyLevels() {
        int difficultyPoints = 1;
        for (Difficulty difficulty : Difficulty.values()) {
            assertEquals(difficultyPoints * 500, calculatePoints(difficulty, 0L));
            assertEquals(difficultyPoints * 375, calculatePoints(difficulty, 15_000L));
            assertEquals(difficultyPoints * 250, calculatePoints(difficulty, 30_000L));
            difficultyPoints++;
        }
    }

    @Test
    void speedBonusRoundsToTheNearestPointWithMillisecondPrecision() {
        assertEquals(1_000, calculatePoints(Difficulty.EASY, 30L));
        assertEquals(999, calculatePoints(Difficulty.EASY, 31L));
        assertEquals(501, calculatePoints(Difficulty.EASY, 29_940L));
        assertEquals(500, calculatePoints(Difficulty.EASY, 29_999L));
        assertEquals(0, calculatePoints(Difficulty.EASY, 30_001L));
        assertEquals(0, calculatePoints(Difficulty.EASY, -1L));
        assertEquals(0, calculatePoints(Difficulty.EASY, null));
    }
}
