package bybjerrum.service;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class QuestionSelection {
    private record Group(long categoryId, Difficulty difficulty) {}

    private static final class Edge {
        final int to;
        final int cost;
        int remaining;
        Edge reverse;

        Edge(int to, int cost, int remaining) {
            this.to = to;
            this.cost = cost;
            this.remaining = remaining;
        }
    }

    private QuestionSelection() {}

    static List<Question> balanced(List<Question> candidates, int amount) {
        List<Question> shuffled = new ArrayList<>(candidates);
        Collections.shuffle(shuffled);
        Map<Group, List<Question>> groups = new LinkedHashMap<>();
        Map<Long, Integer> categories = new LinkedHashMap<>();
        Map<Difficulty, Integer> difficulties = new LinkedHashMap<>();
        List<List<Edge>> graph = new ArrayList<>();
        int source = addNode(graph);
        int sink = addNode(graph);

        for (Question question : shuffled) {
            long categoryId = question.getCategory().getId();
            Difficulty difficulty = question.getDifficulty();
            categories.computeIfAbsent(categoryId, ignored -> addNode(graph));
            difficulties.computeIfAbsent(difficulty, ignored -> addNode(graph));
            groups.computeIfAbsent(new Group(categoryId, difficulty), ignored -> new ArrayList<>()).add(question);
        }

        // A path picks a category and difficulty combination. Increasing marginal
        // costs minimize the sum of squared counts across both sets of filters.
        for (int count = 0; count < amount; count++) {
            int cost = 2 * count + 1;
            categories.values().forEach(category -> addEdge(graph, source, category, cost, 1));
            difficulties.values().forEach(difficulty -> addEdge(graph, difficulty, sink, cost, 1));
        }
        Map<Group, Edge> available = new LinkedHashMap<>();
        groups.forEach((group, questions) -> available.put(group,
                addEdge(graph, categories.get(group.categoryId()), difficulties.get(group.difficulty()), 0, questions.size())));

        for (int picked = 0; picked < amount; picked++) {
            if (!addQuestion(graph, source, sink)) break;
        }

        List<Question> selection = new ArrayList<>();
        groups.forEach((group, questions) ->
                selection.addAll(questions.subList(0, available.get(group).reverse.remaining)));
        Collections.shuffle(selection);
        return selection;
    }

    private static int addNode(List<List<Edge>> graph) {
        graph.add(new ArrayList<>());
        return graph.size() - 1;
    }

    private static Edge addEdge(List<List<Edge>> graph, int from, int to, int cost, int capacity) {
        Edge forward = new Edge(to, cost, capacity);
        Edge reverse = new Edge(from, -cost, 0);
        forward.reverse = reverse;
        reverse.reverse = forward;
        graph.get(from).add(forward);
        graph.get(to).add(reverse);
        return forward;
    }

    private static boolean addQuestion(List<List<Edge>> graph, int source, int sink) {
        int[] distances = new int[graph.size()];
        Arrays.fill(distances, Integer.MAX_VALUE);
        distances[source] = 0;
        Edge[] path = new Edge[graph.size()];

        // Reverse edges let a later path rebalance earlier picks when a
        // category does not have questions at every difficulty.
        for (int pass = 1; pass < graph.size(); pass++) {
            boolean changed = false;
            for (int from = 0; from < graph.size(); from++) {
                if (distances[from] == Integer.MAX_VALUE) continue;
                for (Edge edge : graph.get(from)) {
                    if (edge.remaining == 0 || distances[from] + edge.cost >= distances[edge.to]) continue;
                    distances[edge.to] = distances[from] + edge.cost;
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
