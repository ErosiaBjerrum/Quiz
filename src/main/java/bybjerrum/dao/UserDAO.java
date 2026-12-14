
package bybjerrum.dao;

import bybjerrum.entity.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.hibernate.SessionFactory;

@RequiredArgsConstructor
public class UserDAO {

    private final EntityManagerFactory emf;

    public User createUser(String email, String displayName, String password) {
        return save(new User(email, displayName, password));
    }

    public User createGoogleUser(String email, String displayName, String subject) {
        return save(User.fromGoogle(email, displayName, subject));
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

    public User updateDisplayName(Long userId, String displayName) {
        return emf.unwrap(SessionFactory.class).fromTransaction(db -> {
            User user = db.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
            if (user != null) user.changeDisplayName(displayName);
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
            db.remove(user);
        });
    }

}
