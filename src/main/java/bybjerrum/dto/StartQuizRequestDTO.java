package bybjerrum.dto;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.ScoringMode;
import bybjerrum.entity.QuestionOrder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
public class StartQuizRequestDTO {

    private String username;
    private String avatarId;
    private int numberOfQuestions;
    private List<Difficulty> difficulties;
    private List<Long> categoryIds;
    private ScoringMode scoringMode;
    private QuestionOrder questionOrder;
}
