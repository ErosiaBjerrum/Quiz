package bybjerrum.dao;

import bybjerrum.entity.Contestant;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.User;
import io.javalin.http.UnauthorizedResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.hibernate.SessionFactory;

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

    static User lockAccountForParticipation(EntityManager em, Long userId) {
        if (userId == null) return null;
        // Admission and account deletion both lock the account before any room.
        User user = em.find(User.class, userId, LockModeType.PESSIMISTIC_READ);
        if (user == null) throw new UnauthorizedResponse("Kontoen er ikke længere tilgængelig.");
        return user;
    }

    public ContestantQuizSession admitToRoom(int sessionId, String token, Long userId, String avatarId,
            BiFunction<QuizSession, List<ContestantQuizSession>, String> determineName) {
        return emf.unwrap(SessionFactory.class).fromTransaction(em -> {
            User user = lockAccountForParticipation(em, userId);
            QuizSession session = QuizSessionDAO.lockRoom(em, sessionId);
            String name = determineName.apply(session, getAllBySessionId(em, sessionId));
            Contestant contestant = new Contestant(name, avatarId);
            em.persist(contestant);
            var participation = new ContestantQuizSession(contestant, session);
            participation.setParticipantToken(token);
            participation.setUser(user);
            em.persist(participation);
            return participation;
        });
    }

    public void update(ContestantQuizSession participation) {
        // The gameplay snapshot may still contain an account that has since been deleted.
        emf.unwrap(SessionFactory.class).inTransaction(em -> em.createMutationQuery("""
                UPDATE ContestantQuizSession p
                SET p.score = :score, p.answeredCurrentQuestion = :answered,
                    p.selectedAnswerId = :answer, p.answerElapsedMillis = :elapsed
                WHERE p.id = :id
                """)
                .setParameter("id", participation.getId())
                .setParameter("score", participation.getScore())
                .setParameter("answered", participation.isAnsweredCurrentQuestion())
                .setParameter("answer", participation.getSelectedAnswerId())
                .setParameter("elapsed", participation.getAnswerElapsedMillis())
                .executeUpdate());
    }

    public void delete(ContestantQuizSession participation) {
        emf.unwrap(SessionFactory.class).inTransaction(em -> {
            QuizSessionDAO.lockRoom(em, participation.getQuizSession().getId());
            var player = em.find(ContestantQuizSession.class, participation.getId());
            if (player != null) removeParticipants(em, List.of(player));
        });
    }

    static void removeParticipants(EntityManager em, List<ContestantQuizSession> players) {
        if (players.isEmpty()) return;
        var contestantIds = players.stream().map(player -> player.getContestant().getId()).distinct().toList();
        players.forEach(em::remove);
        em.flush();
        em.createQuery("""
                DELETE FROM Contestant c WHERE c.id IN :contestantIds
                  AND NOT EXISTS (SELECT 1 FROM ContestantQuizSession p WHERE p.contestant.id = c.id)
                  AND NOT EXISTS (SELECT 1 FROM QuizSession q WHERE q.hostContestantId = c.id)
                """).setParameter("contestantIds", contestantIds).executeUpdate();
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
                QuizSession session = QuizSessionDAO.lockRoom(em, sessionId);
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
            return getAllBySessionId(em, sessionId);
        }
    }

    static List<ContestantQuizSession> getAllBySessionId(EntityManager em, int sessionId) {
        return em.createQuery(
                        "SELECT c FROM ContestantQuizSession c WHERE c.quizSession.id = :sessionId",
                        ContestantQuizSession.class)
                .setParameter("sessionId", sessionId)
                .getResultList();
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
