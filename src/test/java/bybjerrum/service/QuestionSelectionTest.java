package bybjerrum.service;

import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QuestionSelectionTest {
    @Test
    void balancesBothFiltersWhenATentativeChoiceNeedsToBeReplaced() {
        Category first = category(1);
        Category second = category(2);
        List<Question> available = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            available.add(new Question("First easy " + i, Difficulty.VERY_EASY, first, List.of()));
            available.add(new Question("First hard " + i, Difficulty.VERY_HARD, first, List.of()));
            available.add(new Question("Second easy " + i, Difficulty.VERY_EASY, second, List.of()));
        }

        List<Question> selected = QuestionSelection.balanced(available, 10);
        assertEquals(10, selected.stream().distinct().count());
        assertEquals(5, selected.stream().filter(question -> question.getCategory() == first).count());
        assertEquals(5, selected.stream().filter(question -> question.getDifficulty() == Difficulty.VERY_EASY).count());
    }

    @Test
    void usesAvailableQuestionsWhenExactBalanceIsImpossible() {
        Category first = category(1);
        Category second = category(2);
        List<Question> available = new ArrayList<>();
        available.add(new Question("Only easy question", Difficulty.VERY_EASY, first, List.of()));
        for (int i = 0; i < 6; i++) {
            available.add(new Question("Hard " + i, Difficulty.VERY_HARD, second, List.of()));
        }

        List<Question> selected = QuestionSelection.balanced(available, 5);
        assertEquals(5, selected.stream().distinct().count());
        assertEquals(1, selected.stream().filter(question -> question.getCategory() == first).count());
        assertEquals(7, QuestionSelection.balanced(available, 10).size());
    }

    private Category category(long id) {
        Category category = new Category("Category " + id);
        category.setId(id);
        return category;
    }
}
