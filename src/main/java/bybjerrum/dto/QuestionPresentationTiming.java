package bybjerrum.dto;

public record QuestionPresentationTiming(long difficultyOffset, long questionOffset, long duration,
                                         int metadataCharacterMillis, int questionCharacterMillis,
                                         String difficultyLabel) {
    private static final int METADATA_CHARACTER_MS = 150;
    private static final int QUESTION_CHARACTER_MS = 55;
    private static final int ELEMENT_PAUSE_MS = 300;
    private static final int ANSWER_PAUSE_MS = 1200;

    public static QuestionPresentationTiming forQuestion(CurrentQuestionDTO question) {
        String difficultyLabel = switch (question.getDifficulty()) {
            case VERY_EASY -> "Meget let";
            case EASY -> "Let";
            case MEDIUM -> "Middel";
            case HARD -> "Svær";
            case VERY_HARD -> "Meget svær";
        };
        long difficultyOffset = question.getCategory() == null ? 0
                : characterCount(question.getCategory()) * METADATA_CHARACTER_MS + ELEMENT_PAUSE_MS;
        long questionOffset = difficultyOffset + characterCount(difficultyLabel) * METADATA_CHARACTER_MS + ELEMENT_PAUSE_MS;
        long duration = questionOffset + characterCount(question.getText()) * QUESTION_CHARACTER_MS + ANSWER_PAUSE_MS;
        return new QuestionPresentationTiming(difficultyOffset, questionOffset, duration,
                METADATA_CHARACTER_MS, QUESTION_CHARACTER_MS, difficultyLabel);
    }

    private static int characterCount(String text) {
        return text.codePointCount(0, text.length());
    }
}
