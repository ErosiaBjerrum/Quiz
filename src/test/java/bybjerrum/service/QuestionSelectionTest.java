package bybjerrum.service;

import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void balanceTakesPrecedenceOverHistoryEvenWithVeryHighLoad() {
        Category first = category(1);
        Question unseen = question(first, Difficulty.EASY);
        Question anotherUnseen = question(first, Difficulty.EASY);
        Question seen = question(category(2), Difficulty.HARD);
        var priorities = Map.of(unseen, new QuestionSelection.Priority(false, 0),
                anotherUnseen, new QuestionSelection.Priority(false, 0),
                seen, new QuestionSelection.Priority(true, 1e18));
        var selected = QuestionSelection.balanced(List.of(unseen, anotherUnseen, seen), 2, priorities);
        assertEquals(2, selected.size());
        assertTrue(selected.contains(seen));
    }

    @Test
    void maximizesUnseenAcrossTheWholeBalancedSelectionBeforeMinimizingLoad() {
        Category first = category(1);
        Category second = category(2);
        Question firstEasy = question(first, Difficulty.EASY);
        Question firstHard = question(first, Difficulty.HARD);
        Question secondEasy = question(second, Difficulty.EASY);
        Question secondHard = question(second, Difficulty.HARD);
        var priorities = Map.of(firstEasy, new QuestionSelection.Priority(false, 0),
                firstHard, new QuestionSelection.Priority(true, 0),
                secondEasy, new QuestionSelection.Priority(true, 1),
                secondHard, new QuestionSelection.Priority(true, 1e18));
        var selected = QuestionSelection.balanced(List.of(firstEasy, firstHard, secondEasy, secondHard), 2, priorities);
        assertEquals(Set.of(firstEasy, secondHard), Set.copyOf(selected));
        assertEquals(List.of(firstEasy), QuestionSelection.balanced(List.of(firstEasy, firstHard), 1, priorities));
    }

    @Test
    void randomizesEqualChoicesAndFinalOrderWithoutDuplicates() {
        Category category = category(1);
        var priorities = new HashMap<Question, QuestionSelection.Priority>();
        var candidates = new ArrayList<Question>();
        for (int i = 0; i < 8; i++) {
            Question question = question(category, Difficulty.EASY);
            candidates.add(question);
            priorities.put(question, new QuestionSelection.Priority(true, 50));
        }

        Set<Set<Question>> choices = new HashSet<>();
        Set<List<Question>> orders = new HashSet<>();
        for (int i = 0; i < 30; i++) {
            var selection = QuestionSelection.balanced(candidates, 4, priorities);
            assertEquals(4, Set.copyOf(selection).size());
            choices.add(Set.copyOf(selection));
            orders.add(QuestionSelection.balanced(candidates, 8, priorities));
        }
        assertTrue(choices.size() > 1);
        assertTrue(orders.size() > 1);
    }

    @Test
    void randomizesGloballyTiedSelectionsWithDifferentIndividualLoads() {
        Category first = category(1);
        Category second = category(2);
        Question firstEasy = question(first, Difficulty.EASY);
        Question firstHard = question(first, Difficulty.HARD);
        Question secondEasy = question(second, Difficulty.EASY);
        Question secondHard = question(second, Difficulty.HARD);
        var candidates = List.of(firstEasy, firstHard, secondEasy, secondHard);
        var priorities = Map.of(firstEasy, new QuestionSelection.Priority(true, 1),
                firstHard, new QuestionSelection.Priority(true, 3),
                secondEasy, new QuestionSelection.Priority(true, 3),
                secondHard, new QuestionSelection.Priority(true, 5));
        Set<Set<Question>> choices = new HashSet<>();
        for (int i = 0; i < 80; i++) {
            choices.add(Set.copyOf(QuestionSelection.balanced(candidates, 2, priorities)));
        }
        assertEquals(Set.of(Set.of(firstEasy, secondHard), Set.of(firstHard, secondEasy)), choices);
    }

    @Test
    void matchesEveryPossibleSubsetOfSmallCandidatePools() {
        Random random = new Random(603);
        List<Category> categories = List.of(category(1), category(2), category(3));
        for (int pool = 0; pool < 120; pool++) {
            int size = 5 + random.nextInt(6);
            var candidates = new ArrayList<Question>();
            var priorities = new HashMap<Question, QuestionSelection.Priority>();
            for (int i = 0; i < size; i++) {
                var question = question(categories.get(random.nextInt(categories.size())),
                        Difficulty.values()[random.nextInt(3)]);
                boolean seen = random.nextBoolean();
                double load = seen ? random.nextInt(7) * 0.1 : 0;
                candidates.add(question);
                priorities.put(question, new QuestionSelection.Priority(seen, load));
            }
            for (int amount = 1; amount <= size; amount++) {
                var selected = QuestionSelection.balanced(candidates, amount, priorities);
                assertEquals(amount, Set.copyOf(selected).size());
                assertEquals(bestPossible(candidates, amount, priorities), objectives(selected, priorities),
                        "Candidate pool " + pool + ", selection size " + amount);
            }
        }
    }

    private record Objectives(long balanceCost, long unseen, BigDecimal load) {
        static final Comparator<Objectives> ORDER = Comparator.comparingLong(Objectives::balanceCost)
                .thenComparing(Comparator.comparingLong(Objectives::unseen).reversed())
                .thenComparing(Objectives::load);
    }

    private static Objectives bestPossible(List<Question> candidates, int amount,
                                           Map<Question, QuestionSelection.Priority> priorities) {
        Objectives best = null;
        for (int mask = 1; mask < (1 << candidates.size()); mask++) {
            if (Integer.bitCount(mask) != amount) continue;
            List<Question> subset = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                if ((mask & (1 << i)) != 0) subset.add(candidates.get(i));
            }
            Objectives current = objectives(subset, priorities);
            if (best == null || Objectives.ORDER.compare(current, best) < 0) best = current;
        }
        return best;
    }

    private static Objectives objectives(List<Question> selection, Map<Question, QuestionSelection.Priority> priorities) {
        var byCategory = selection.stream().collect(groupingBy(q -> q.getCategory().getId(), counting()));
        var byDifficulty = selection.stream().collect(groupingBy(Question::getDifficulty, counting()));
        long balanceCost = byCategory.values().stream().mapToLong(count -> count * count).sum()
                + byDifficulty.values().stream().mapToLong(count -> count * count).sum();
        var picked = selection.stream().map(priorities::get).toList();
        long unseen = picked.stream().filter(priority -> !priority.seen()).count();
        BigDecimal load = picked.stream().map(priority -> BigDecimal.valueOf(priority.load()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Objectives(balanceCost, unseen, load.stripTrailingZeros());
    }

    private Question question(Category category, Difficulty difficulty) {
        return new Question("Question", difficulty, category, List.of());
    }

    private Category category(long id) {
        Category category = new Category("Category " + id);
        category.setId(id);
        return category;
    }
}
