package bybjerrum.service;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.ScoringMode;
import org.junit.jupiter.api.Test;

import static bybjerrum.service.QuizService.calculateMultiplayerPoints;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MultiplayerScoringTest {
    @Test
    void bothModelsUseTheFiveDifficultyLevels() {
        int classic = 1;
        for (Difficulty difficulty : Difficulty.values()) {
            assertEquals(classic, calculateMultiplayerPoints(difficulty, ScoringMode.CLASSIC, 0L));
            assertEquals(classic, calculateMultiplayerPoints(difficulty, ScoringMode.CLASSIC, 30_000L));
            assertEquals(classic * 500, calculateMultiplayerPoints(difficulty, ScoringMode.SPEED_BONUS, 0L));
            assertEquals(classic * 375, calculateMultiplayerPoints(difficulty, ScoringMode.SPEED_BONUS, 15_000L));
            assertEquals(classic * 250, calculateMultiplayerPoints(difficulty, ScoringMode.SPEED_BONUS, 30_000L));
            classic++;
        }
    }

    @Test
    void speedBonusRoundsToTheNearestPointWithMillisecondPrecision() {
        assertEquals(1_000, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, 30L));
        assertEquals(999, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, 31L));
        assertEquals(501, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, 29_940L));
        assertEquals(500, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, 29_999L));
        assertEquals(0, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, 30_001L));
        assertEquals(0, calculateMultiplayerPoints(Difficulty.EASY, ScoringMode.SPEED_BONUS, null));
    }
}
