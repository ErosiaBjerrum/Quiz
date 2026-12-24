package bybjerrum.dto;

import bybjerrum.entity.Difficulty;

import java.util.List;
import java.util.Map;

public record AdminOverviewResponse(long activeQuestions, long questionsWithImage,
                                    List<CategoryStatistics> categories, List<RecentQuestion> recentQuestions) {
    public record CategoryStatistics(Long id, String name, Map<Difficulty, Long> counts, String iconKey) {}
    public record RecentQuestion(Long questionId, Long categoryId, String category, String question, Difficulty difficulty) {}
}
