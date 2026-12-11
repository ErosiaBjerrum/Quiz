package bybjerrum.dao;

import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.QuizSession;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.function.BiFunction;

@RequiredArgsConstructor
public class ContestantQuizSessionDAO {

    private final EntityManagerFactory emf;

    public ContestantQuizSession create(ContestantQuizSession participation) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            em.persist(participation);
            em.getTransaction().commit();
            return participation;
        }
    }

    public ContestantQuizSession update(ContestantQuizSession participation) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            ContestantQuizSession updated = em.merge(participation);
            em.getTransaction().commit();
            return updated;
        }
    }

    public void delete(ContestantQuizSession participation) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            em.remove(em.getReference(ContestantQuizSession.class, participation.getId()));
            em.getTransaction().commit();
        }
    }

    public ContestantQuizSession getBySessionId(int sessionId) {
        try (EntityManager em = emf.createEntityManager()) {
            return getBySessionId(em, sessionId);
        }
    }

    public <T> T withLockedQuizParticipation(int sessionId, BiFunction<QuizSession, ContestantQuizSession, T> action) {
        try (EntityManager em = emf.createEntityManager()) {
            var transaction = em.getTransaction();
            transaction.begin();
            try {
                QuizSession session = em.find(QuizSession.class, sessionId, LockModeType.PESSIMISTIC_WRITE);
                ContestantQuizSession participation = session == null ? null : getBySessionId(em, sessionId);
                T result = action.apply(session, participation);
                transaction.commit();
                return result;
            } catch (RuntimeException e) {
                if (transaction.isActive()) {
                    transaction.rollback();
                }
                throw e;
            }
        }
    }

    private ContestantQuizSession getBySessionId(EntityManager em, int sessionId) {
        return em.createQuery(
                        "SELECT c FROM ContestantQuizSession c WHERE c.quizSession.id = :sessionId",
                        ContestantQuizSession.class)
                .setParameter("sessionId", sessionId)
                .setMaxResults(1)
                .getResultStream()
                .findFirst()
                .orElse(null);
    }

    public List<ContestantQuizSession> getAllBySessionId(int sessionId) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery(
                            "SELECT c FROM ContestantQuizSession c " +
                                    "WHERE c.quizSession.id = :sessionId",
                            ContestantQuizSession.class
                    )
                    .setParameter("sessionId", sessionId)
                    .getResultList();
        }
    }

    public ContestantQuizSession getByToken(String token) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery(
                            "SELECT c FROM ContestantQuizSession c JOIN FETCH c.quizSession " +
                                    "WHERE c.participantToken = :token",
                            ContestantQuizSession.class
                    )
                    .setParameter("token", token)
                    .getResultStream()
                    .findFirst()
                    .orElse(null);
        }
    }

}
