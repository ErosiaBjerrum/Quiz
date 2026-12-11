package bybjerrum.dto;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.ScoringMode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
public class StartQuizRequestDTO {

    private String username;
    private int numberOfQuestions;
    private Difficulty difficulty;
    private Long categoryId;
    private List<Difficulty> difficulties;
    private List<Long> categoryIds;
    private ScoringMode scoringMode;
}
