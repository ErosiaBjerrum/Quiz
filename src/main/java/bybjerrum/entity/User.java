
package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.mindrot.jbcrypt.BCrypt;

import java.time.Instant;

@Entity
@Getter
@NoArgsConstructor
@Table(name = "app_users", uniqueConstraints = @UniqueConstraint(name = "uq_app_users_email", columnNames = "email"))
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 254)
    private String email;

    @Column(nullable = false)
    private String displayName;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @Column(unique = true)
    private String googleSubject;

    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role = Role.USER;

    // Hashes the password before saving it,
    // so the original password is never stored in the database.
    public User(String email, String displayName, String password) {
        this.email = email;
        this.displayName = displayName;
        this.passwordHash = BCrypt.hashpw(
                password,
                BCrypt.gensalt(10)
        );
    }

    public static User fromGoogle(String email, String displayName, String subject) {
        User user = new User();
        user.email = email;
        user.displayName = displayName;
        user.googleSubject = subject;
        return user;
    }

    public boolean verifyPassword(String password) {
        return passwordHash != null && BCrypt.checkpw(password, passwordHash);
    }

    public void changeDisplayName(String displayName) {
        this.displayName = displayName;
    }

}
