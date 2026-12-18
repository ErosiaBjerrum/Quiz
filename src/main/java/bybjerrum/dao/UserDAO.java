
package bybjerrum.dao;

import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Contestant;
import bybjerrum.entity.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.hibernate.SessionFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RequiredArgsConstructor
public class UserDAO {

    private final EntityManagerFactory emf;

    public User createUser(String email, String displayName, String password) {
        return createUser(email, displayName, password, null);
    }

    public User createUser(String email, String displayName, String password, String avatarId) {
        User user = new User(email, displayName, password);
        user.changeAvatar(avatarId);
        return save(user);
    }

    public User createGoogleUser(String email, String displayName, String subject) {
        return createGoogleUser(email, displayName, subject, null);
    }

    public User createGoogleUser(String email, String displayName, String subject, String avatarId) {
        User user = User.fromGoogle(email, displayName, subject);
        user.changeAvatar(avatarId);
        return save(user);
    }

    private User save(User user) {
        emf.unwrap(SessionFactory.class).inTransaction(db -> db.persist(user));
        return user;
    }

    public User findByEmail(String email) {

        try (EntityManager em = emf.createEntityManager()) {

            return em.createQuery(
                            "SELECT u FROM User u WHERE u.email = :email",
                            User.class
                    )
                    .setParameter("email", email)
                    .getResultStream()
                    .findFirst()
                    .orElse(null);
        }
    }

    public User findByGoogleSubject(String subject) {
        return emf.unwrap(SessionFactory.class).fromSession(db -> db
                .createQuery("SELECT u FROM User u WHERE u.googleSubject = :subject", User.class)
                .setParameter("subject", subject)
                .uniqueResult());
    }

    public User findById(Long id) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.find(User.class, id);
        }
    }

    public User updateProfile(Long userId, String displayName, String avatarId, boolean updateAvatar) {
        return emf.unwrap(SessionFactory.class).fromTransaction(db -> {
            User user = db.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
            if (user != null) {
                if (displayName != null) user.changeDisplayName(displayName);
                if (updateAvatar) user.changeAvatar(avatarId);
            }
            return user;
        });
    }

    public void deleteAccount(Long userId) {
        emf.unwrap(SessionFactory.class).inTransaction(db -> {
            User user = db.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
            if (user == null) return;
            db.createMutationQuery("delete from RefreshSession s where s.user.id = :userId")
                    .setParameter("userId", userId)
                    .executeUpdate();
            db.createMutationQuery("delete from UserQuestionHistory h where h.id.userId = :userId")
                    .setParameter("userId", userId)
                    .executeUpdate();

            // Room order serializes overlapping deletions. Admission and quiz start use the same room lock.
            var sessionIds = db.createNativeQuery("""
                    SELECT q.id FROM quizsession q
                    WHERE EXISTS (
                        SELECT 1 FROM contestantquizsession p WHERE p.quizsession_id = q.id AND p.user_id = :userId
                    )
                    ORDER BY q.id FOR UPDATE
                    """, Integer.class)
                    .setParameter("userId", userId)
                    .getResultList();
            Map<Contestant, List<ContestantQuizSession>> nameConflicts = new LinkedHashMap<>();
            for (int sessionId : sessionIds) {
                var players = ContestantQuizSessionDAO.getAllBySessionId(db, sessionId);
                players.stream()
                        .filter(player -> player.getUser() != null && userId.equals(player.getUser().getId()))
                        .forEach(player -> nameConflicts.computeIfAbsent(player.getContestant(), ignored -> new ArrayList<>())
                                .addAll(players));
            }
            // A contestant can belong to several quizzes in a reused room.
            nameConflicts.forEach((contestant, players) -> {
                contestant.setUsername(anonymousName(players));
                contestant.setAvatarId(null);
            });
            db.createMutationQuery("update ContestantQuizSession p set p.user = null where p.user.id = :userId")
                    .setParameter("userId", userId)
                    .executeUpdate();
            db.remove(user);
        });
    }

    private static String anonymousName(List<ContestantQuizSession> players) {
        var names = players.stream().map(player -> player.getContestant().getUsername())
                .filter(name -> name != null).map(String::strip).toList();
        String candidate = "Anonym 1";
        for (int number = 2; names.stream().anyMatch(candidate::equalsIgnoreCase); number++) {
            candidate = "Anonym " + number;
        }
        return candidate;
    }

}
