package bybjerrum.service;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class QuestionSelection {
    private record Group(long categoryId, Difficulty difficulty) {}
    record Priority(boolean seen, double load) {}

    private record Cost(int balance, int seen, BigDecimal load, long tieBreaker) implements Comparable<Cost> {
        private static final Cost ZERO = new Cost(0, 0, BigDecimal.ZERO, 0);

        Cost plus(Cost other) {
            return new Cost(balance + other.balance, seen + other.seen, load.add(other.load),
                    tieBreaker + other.tieBreaker);
        }

        Cost negate() {
            return new Cost(-balance, -seen, load.negate(), -tieBreaker);
        }

        @Override
        public int compareTo(Cost other) {
            int order = Integer.compare(balance, other.balance);
            if (order != 0) return order;
            order = Integer.compare(seen, other.seen);
            if (order != 0) return order;
            order = load.compareTo(other.load);
            return order != 0 ? order : Long.compare(tieBreaker, other.tieBreaker);
        }
    }

    private record AvailableQuestions(Edge edge, List<Question> questions) {}

    private static final class Edge {
        final int to;
        final Cost cost;
        int remaining;
        Edge reverse;

        Edge(int to, Cost cost, int remaining) {
            this.to = to;
            this.cost = cost;
            this.remaining = remaining;
        }
    }

    private QuestionSelection() {}

    static List<Question> balanced(List<Question> candidates, int amount) {
        return balanced(candidates, amount, Map.of());
    }

    static List<Question> balanced(List<Question> candidates, int amount, Map<Question, Priority> priorities) {
        List<Question> shuffled = new ArrayList<>(candidates);
        Collections.shuffle(shuffled);
        Map<Group, List<Question>> groups = new LinkedHashMap<>();
        Map<Long, Integer> categories = new LinkedHashMap<>();
        Map<Difficulty, Integer> difficulties = new LinkedHashMap<>();
        Map<Question, Integer> shuffledRanks = new HashMap<>();
        List<List<Edge>> graph = new ArrayList<>();
        int source = addNode(graph);
        int sink = addNode(graph);

        for (Question question : shuffled) {
            long categoryId = question.getCategory().getId();
            Difficulty difficulty = question.getDifficulty();
            categories.computeIfAbsent(categoryId, ignored -> addNode(graph));
            difficulties.computeIfAbsent(difficulty, ignored -> addNode(graph));
            groups.computeIfAbsent(new Group(categoryId, difficulty), ignored -> new ArrayList<>()).add(question);
            if (!priorities.isEmpty()) shuffledRanks.put(question, shuffledRanks.size());
        }

        // A path picks a category and difficulty combination. Increasing marginal
        // costs minimize the sum of squared counts across both sets of filters.
        for (int count = 0; count < amount; count++) {
            Cost cost = new Cost(2 * count + 1, 0, BigDecimal.ZERO, 0);
            categories.values().forEach(category -> addEdge(graph, source, category, cost, 1));
            difficulties.values().forEach(difficulty -> addEdge(graph, difficulty, sink, cost, 1));
        }
        List<AvailableQuestions> available = new ArrayList<>();
        Comparator<Priority> priorityOrder = Comparator.comparing(Priority::seen).thenComparingDouble(Priority::load);
        groups.forEach((group, questions) -> {
            int category = categories.get(group.categoryId());
            int difficulty = difficulties.get(group.difficulty());
            if (priorities.isEmpty()) {
                Edge edge = addEdge(graph, category, difficulty, Cost.ZERO, questions.size());
                available.add(new AvailableQuestions(edge, questions));
            } else {
                // Questions in the same group are interchangeable for balance.
                // At most amount of them can be selected. Stable sorting preserves shuffled ties.
                questions.sort(Comparator.comparing(priorities::get, priorityOrder));
                for (Question question : questions.subList(0, Math.min(amount, questions.size()))) {
                    Priority priority = priorities.get(question);
                    // Exact sums keep forward and reverse costs consistent across augmenting paths.
                    Cost cost = new Cost(0, priority.seen ? 1 : 0, BigDecimal.valueOf(priority.load),
                            shuffledRanks.get(question));
                    Edge edge = addEdge(graph, category, difficulty, cost, 1);
                    available.add(new AvailableQuestions(edge, List.of(question)));
                }
            }
        });

        for (int picked = 0; picked < amount; picked++) {
            if (!addQuestion(graph, source, sink)) break;
        }

        List<Question> selection = new ArrayList<>();
        for (AvailableQuestions group : available) {
            selection.addAll(group.questions.subList(0, group.edge.reverse.remaining));
        }
        Collections.shuffle(selection);
        return selection;
    }

    private static int addNode(List<List<Edge>> graph) {
        graph.add(new ArrayList<>());
        return graph.size() - 1;
    }

    private static Edge addEdge(List<List<Edge>> graph, int from, int to, Cost cost, int capacity) {
        Edge forward = new Edge(to, cost, capacity);
        Edge reverse = new Edge(from, cost.negate(), 0);
        forward.reverse = reverse;
        reverse.reverse = forward;
        graph.get(from).add(forward);
        graph.get(to).add(reverse);
        return forward;
    }

    private static boolean addQuestion(List<List<Edge>> graph, int source, int sink) {
        Cost[] distances = new Cost[graph.size()];
        distances[source] = Cost.ZERO;
        Edge[] path = new Edge[graph.size()];

        // Reverse edges let a later path rebalance earlier picks when a
        // category does not have questions at every difficulty.
        for (int pass = 1; pass < graph.size(); pass++) {
            boolean changed = false;
            for (int from = 0; from < graph.size(); from++) {
                if (distances[from] == null) continue;
                for (Edge edge : graph.get(from)) {
                    if (edge.remaining == 0) continue;
                    Cost distance = distances[from].plus(edge.cost);
                    if (distances[edge.to] != null && distance.compareTo(distances[edge.to]) >= 0) continue;
                    distances[edge.to] = distance;
                    path[edge.to] = edge;
                    changed = true;
                }
            }
            if (!changed) break;
        }

        if (path[sink] == null) return false;
        for (int node = sink; node != source; ) {
            Edge edge = path[node];
            edge.remaining--;
            edge.reverse.remaining++;
            node = edge.reverse.to;
        }
        return true;
    }
}
