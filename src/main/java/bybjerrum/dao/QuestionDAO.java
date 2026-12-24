package bybjerrum.dao;

import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.TypedQuery;
import bybjerrum.entity.QuestionImage;
import lombok.RequiredArgsConstructor;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RequiredArgsConstructor
public class QuestionDAO {

    private final EntityManagerFactory emf;

    public Question create(Question question) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            em.persist(question);
            em.getTransaction().commit();
            return question;
        }
    }

    public Set<Question> get() {
        try (EntityManager em = emf.createEntityManager()) {
            return new HashSet<>(
                    em.createQuery(
                            "SELECT DISTINCT q FROM Question q JOIN FETCH q.category LEFT JOIN FETCH q.answers WHERE q.active AND NOT q.replaced AND q.category.active",
                            Question.class
                    ).getResultList()
            );
        }
    }

    public QuestionImage getImage(UUID id) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.find(QuestionImage.class, id);
        }
    }

    public List<Question> getQuestionsForFilters(List<Difficulty> difficulties, List<Category> categories) {
        try (EntityManager em = emf.createEntityManager()) {
            return getQuestionsForFilters(em, difficulties, categories);
        }
    }

    public List<Question> getQuestionsForFilters(EntityManager em, Collection<Difficulty> difficulties,
                                                  Collection<Category> categories) {
        return filteredQuery(em, "SELECT q FROM Question q JOIN FETCH q.category", Question.class,
                difficulties, categories).getResultList();
    }

    public long countQuestionsForFilters(List<Difficulty> difficulties, List<Category> categories) {
        try (EntityManager em = emf.createEntityManager()) {
            return filteredQuery(em, "SELECT count(q) FROM Question q JOIN q.category", Long.class,
                    difficulties, categories).getSingleResult();
        }
    }

    private <T> TypedQuery<T> filteredQuery(EntityManager em, String select, Class<T> resultType,
                                            Collection<Difficulty> difficulties, Collection<Category> categories) {
        String jpql = select + " WHERE q.difficulty IS NOT NULL AND q.active AND NOT q.replaced AND q.category.active";
        if (!difficulties.isEmpty()) jpql += " AND q.difficulty IN :difficulties";
        if (!categories.isEmpty()) jpql += " AND q.category IN :categories";
        TypedQuery<T> query = em.createQuery(jpql, resultType);
        if (!difficulties.isEmpty()) query.setParameter("difficulties", difficulties);
        if (!categories.isEmpty()) query.setParameter("categories", categories);
        return query;
    }
}
