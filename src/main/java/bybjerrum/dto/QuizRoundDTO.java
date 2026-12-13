package bybjerrum.dto;

public record QuizRoundDTO(CurrentQuestionDTO question, Progress progress) {
    public record Progress(int current, int total) {}
}
