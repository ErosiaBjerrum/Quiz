package bybjerrum.dao;

import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import jakarta.persistence.EntityManager;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

public class QuestionAdminDAO {
    public record Filter(String search, Long categoryId, Difficulty difficulty, Boolean hasImage,
                         Boolean active, boolean oldestFirst, int page, int pageSize) {}
    public record Page(List<Question> questions, long matches, long total) {}
    public record TextEntry(Long id, String text) {}

    public Page findPage(EntityManager em, Filter filter) {
        var where = new StringBuilder(" WHERE NOT q.replaced");
        Map<String, Object> parameters = new HashMap<>();
        if (!filter.search().isBlank()) {
            where.append(" AND locate(:search, lower(q.text)) > 0");
            parameters.put("search", filter.search());
        }
        if (filter.categoryId() != null) {
            where.append(" AND q.category.id = :category");
            parameters.put("category", filter.categoryId());
        }
        if (filter.difficulty() != null) {
            where.append(" AND q.difficulty = :difficulty");
            parameters.put("difficulty", filter.difficulty());
        }
        if (filter.hasImage() != null) {
            where.append(filter.hasImage() ? " AND q.imageId IS NOT NULL" : " AND q.imageId IS NULL");
        }
        if (filter.active() != null) {
            where.append(" AND q.active = :active");
            parameters.put("active", filter.active());
        }

        String order = " ORDER BY coalesce(q.originalId, q.id)" + (filter.oldestFirst() ? " ASC" : " DESC");
        var count = em.createQuery("SELECT count(q) FROM Question q" + where, Long.class);
        var ids = em.createQuery("SELECT q.id FROM Question q" + where + order, Long.class);
        parameters.forEach((name, value) -> {
            count.setParameter(name, value);
            ids.setParameter(name, value);
        });
        long matches = count.getSingleResult();
        long total = em.createQuery("SELECT count(q) FROM Question q WHERE NOT q.replaced", Long.class)
                .getSingleResult();
        var pageIds = ids.setFirstResult((filter.page() - 1) * filter.pageSize())
                .setMaxResults(filter.pageSize()).getResultList();
        if (pageIds.isEmpty()) return new Page(List.of(), matches, total);

        var loaded = em.createQuery("""
                SELECT q FROM Question q LEFT JOIN FETCH q.category LEFT JOIN FETCH q.answers
                WHERE q.id IN :ids
                """, Question.class).setParameter("ids", pageIds).getResultList();
        Map<Long, Question> byId = new HashMap<>();
        loaded.forEach(question -> byId.put(question.getId(), question));
        var ordered = new ArrayList<Question>();
        pageIds.forEach(id -> { if (byId.containsKey(id)) ordered.add(byId.get(id)); });
        return new Page(ordered, matches, total);
    }

    public List<TextEntry> questionTexts(EntityManager em) {
        return em.createQuery("""
                SELECT q.id, q.text FROM Question q WHERE NOT q.replaced AND q.text IS NOT NULL
                """, TextEntry.class).getResultList();
    }
}
