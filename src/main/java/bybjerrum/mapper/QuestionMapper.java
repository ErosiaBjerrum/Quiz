package bybjerrum.mapper;

import bybjerrum.dto.AnswerResponseDTO;
import bybjerrum.dto.CurrentQuestionDTO;
import bybjerrum.dto.QuestionResponseDTO;
import bybjerrum.entity.Question;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class QuestionMapper {

    public static QuestionResponseDTO toDTO(Question question) {
        return new QuestionResponseDTO(
                question.getId(),
                question.getText(),
                question.getDifficulty(),
                question.getCategory().getName(),
                shuffledOptions(question, 0, -1),
                question.getCategory().getIconKey()
        );
    }

    public static CurrentQuestionDTO toCurrentQuestionDTO(Question question, int sessionId, int roundIndex) {
        return new CurrentQuestionDTO(
                question.getId(),
                question.getText(),
                question.getDifficulty(),
                question.getCategory() == null ? null : question.getCategory().getName(),
                question.getDifficulty().getBasePoints(),
                shuffledOptions(question, sessionId, roundIndex),
                imagePath(question),
                question.getCategory() == null ? null : question.getCategory().getIconKey()
        );
    }

    public static String imagePath(Question question) {
        return question.getImageId() == null ? null : "/questions/images/" + question.getImageId();
    }

    private static List<AnswerResponseDTO> shuffledOptions(Question question, int sessionId, int roundIndex) {
        var answers = new ArrayList<AnswerResponseDTO>();
        AnswerOptions.forRound(sessionId, roundIndex, question)
                .forEach((id, answer) -> answers.add(new AnswerResponseDTO(id, answer.getText())));
        Collections.shuffle(answers);
        return answers;
    }

}
