package bybjerrum.dto;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.QuestionOrder;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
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
    private QuestionOrder questionOrder;
    private Integer teamCount;

    @JsonSetter("teamCount")
    private void readTeamCount(JsonNode value) {
        if (value != null && !value.isNull() && (!value.isIntegralNumber() || !value.canConvertToInt())) {
            throw new IllegalArgumentException("Antal hold skal være et heltal.");
        }
        teamCount = value == null || value.isNull() ? null : value.intValue();
    }
}
