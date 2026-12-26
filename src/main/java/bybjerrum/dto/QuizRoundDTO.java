package bybjerrum.dto;

public record QuizRoundDTO(CurrentQuestionDTO question, Progress progress, long serverTime, long answerStart, long deadline) {
    public record Progress(int current, int total) {}
}
