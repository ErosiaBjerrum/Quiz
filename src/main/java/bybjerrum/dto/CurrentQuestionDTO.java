package bybjerrum.dto;

import bybjerrum.entity.Difficulty;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

@Getter
@AllArgsConstructor
public class CurrentQuestionDTO {

    private Long id;
    private String text;
    private Difficulty difficulty;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String category;
    private int basePoints;
    private List<AnswerResponseDTO> answers;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String imagePath;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String categoryIconKey;
}
