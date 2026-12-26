package bybjerrum.dao;

import bybjerrum.dto.AdminOverviewResponse.RecentQuestion;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class QuestionAdminDAO {
    public record Filter(String search, Long categoryId, Difficulty difficulty, Boolean hasImage,
                         Boolean active, boolean oldestFirst, int page, int pageSize) {}
    public record Page(List<Question> questions, long matches, long total) {}
    public record TextEntry(Long id, String text, UUID imageId) {}
    public record DifficultyCount(Long categoryId, Difficulty difficulty, Long count, Long withImage) {}
    private record Criteria(String where, Map<String, Object> parameters) {}

    private Criteria criteria(Filter filter) {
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
        return new Criteria(where.toString(), parameters);
    }

    public Page findPage(EntityManager em, Filter filter) {
        var criteria = criteria(filter);
        String order = " ORDER BY coalesce(q.originalId, q.id)" + (filter.oldestFirst() ? " ASC" : " DESC");
        var count = em.createQuery("SELECT count(q) FROM Question q" + criteria.where(), Long.class);
        var ids = em.createQuery("SELECT q.id FROM Question q" + criteria.where() + order, Long.class);
        criteria.parameters().forEach((name, value) -> {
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

    public int setActiveForFilter(EntityManager em, Filter filter, boolean active) {
        var criteria = criteria(filter);
        var update = em.createQuery("UPDATE Question q SET q.active = :newActive" + criteria.where());
        update.setParameter("newActive", active);
        criteria.parameters().forEach(update::setParameter);
        return update.executeUpdate();
    }

    public List<TextEntry> questionTexts(EntityManager em) {
        return em.createQuery("""
                SELECT q.id, q.text, q.imageId FROM Question q WHERE NOT q.replaced AND q.text IS NOT NULL
                """, TextEntry.class).getResultList();
    }

    public Map<UUID, String> imageHashes(EntityManager em, Set<UUID> ids) {
        Map<UUID, String> hashes = new HashMap<>();
        if (ids.isEmpty()) return hashes;
        // Only hash images for matching question texts. No image bytes leave PostgreSQL.
        var rows = em.unwrap(Session.class).createNativeQuery("""
                SELECT id, encode(sha256(content), 'hex') FROM question_image WHERE id IN (:ids)
                """, Object[].class).setParameter("ids", ids).getResultList();
        for (Object[] row : rows) hashes.put((UUID) row[0], (String) row[1]);
        return hashes;
    }

    public List<DifficultyCount> activeDifficultyCounts(EntityManager em) {
        return em.createQuery("""
                SELECT c.id, q.difficulty, count(q), count(q.imageId)
                FROM Question q LEFT JOIN q.category c
                WHERE q.active AND NOT q.replaced
                GROUP BY c.id, q.difficulty
                """, DifficultyCount.class).getResultList();
    }

    public List<RecentQuestion> recentQuestions(EntityManager em) {
        return em.createQuery("""
                SELECT coalesce(q.originalId, q.id), c.id, c.name, q.text, q.difficulty
                FROM Question q LEFT JOIN q.category c
                WHERE NOT q.replaced
                ORDER BY coalesce(q.originalId, q.id) DESC
                """, RecentQuestion.class).setMaxResults(6).getResultList();
    }
}
