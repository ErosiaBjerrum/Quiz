package bybjerrum.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum Difficulty {
    VERY_EASY(1),
    EASY(2),
    MEDIUM(3),
    HARD(4),
    VERY_HARD(5);

    private final int basePoints;

    public int getMaxPoints() {
        return basePoints * 500;
    }
}
