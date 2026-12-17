package bybjerrum.dao;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import org.hibernate.SessionFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static bybjerrum.entity.QuizQuestionReceipt.MAX_ROUNDS;

@RequiredArgsConstructor
public class QuestionHistoryDAO {
    public record Entry(Long questionId, Instant lastSeenAt, Long viewCount) {}

    public record Presentation(int sessionId, long userId, int round, long questionId) {
        public Presentation {
            if (round < 1 || round > MAX_ROUNDS) throw new IllegalArgumentException("Invalid presentation round");
        }
    }

    private final EntityManagerFactory emf;

    public List<Entry> findForSelection(Set<Long> userIds, Set<Long> questionIds) {
        try (var em = emf.createEntityManager()) {
            return findForSelection(em, userIds, questionIds);
        }
    }

    public List<Entry> findForSelection(EntityManager em, Set<Long> userIds, Set<Long> questionIds) {
        return em.createQuery("""
                SELECT h.id.questionId, h.lastSeenAt, h.viewCount
                FROM UserQuestionHistory h
                WHERE h.id.userId IN :userIds AND h.id.questionId IN :questionIds
                """, Entry.class)
                .setParameter("userIds", userIds)
                .setParameter("questionIds", questionIds)
                .getResultList();
    }

    public void recordPresentation(Presentation presentation, Instant seenAt) {
        emf.unwrap(SessionFactory.class).inTransaction(em -> {
            long userId = presentation.userId();
            var users = em.createNativeQuery("SELECT id FROM app_users WHERE id = :id FOR SHARE", Long.class)
                    .setParameter("id", userId).getResultList();
            if (users.isEmpty()) return;

            int recorded = em.createNativeMutationQuery("""
                    INSERT INTO quiz_question_receipt (user_id, quiz_session_id, presented_rounds)
                    VALUES (:userId, :sessionId, :roundBit)
                    ON CONFLICT (user_id, quiz_session_id) DO UPDATE SET
                        presented_rounds = quiz_question_receipt.presented_rounds | excluded.presented_rounds
                    WHERE (quiz_question_receipt.presented_rounds & excluded.presented_rounds) = 0
                    """)
                    .setParameter("userId", userId)
                    .setParameter("sessionId", presentation.sessionId())
                    .setParameter("roundBit", 1 << (presentation.round() - 1))
                    .executeUpdate();
            if (recorded == 0) return;

            em.createNativeMutationQuery("""
                    INSERT INTO user_question_history (user_id, question_id, last_seen_at, view_count)
                    VALUES (:userId, coalesce((SELECT original_id FROM question WHERE id = :questionId), :questionId), :seenAt, 1)
                    ON CONFLICT (question_id, user_id) DO UPDATE SET
                        last_seen_at = greatest(user_question_history.last_seen_at, excluded.last_seen_at),
                        view_count = user_question_history.view_count + 1
                    """)
                    .setParameter("userId", userId)
                    .setParameter("questionId", presentation.questionId())
                    .setParameter("seenAt", seenAt)
                    .executeUpdate();
        });
    }
}
