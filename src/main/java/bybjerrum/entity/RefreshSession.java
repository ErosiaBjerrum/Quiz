package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "refresh_sessions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RefreshSession {
    private static final Duration INACTIVITY = Duration.ofDays(30);
    private static final Duration MAX_AGE = Duration.ofDays(90);

    @Id
    private UUID id;

    @ManyToOne(optional = false)
    private User user;

    @Column(nullable = false, length = 64)
    private String tokenHash;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    public RefreshSession(User user, String tokenHash, Instant now) {
        this.id = UUID.randomUUID();
        this.user = user;
        this.createdAt = now;
        renew(tokenHash, now);
    }

    public boolean isActive(Instant now) {
        return now.isBefore(expiresAt);
    }

    public void renew(String newTokenHash, Instant now) {
        tokenHash = newTokenHash;
        Instant inactivityLimit = now.plus(INACTIVITY);
        Instant absoluteLimit = createdAt.plus(MAX_AGE);
        expiresAt = inactivityLimit.isBefore(absoluteLimit) ? inactivityLimit : absoluteLimit;
    }
}
