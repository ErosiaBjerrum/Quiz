package bybjerrum.security;

import bybjerrum.entity.RefreshSession;
import bybjerrum.entity.User;
import com.auth0.jwt.exceptions.JWTVerificationException;
import io.javalin.http.Context;
import io.javalin.http.UnauthorizedResponse;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

public class AuthSessions {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SessionFactory database;
    private final TokenService tokens;
    private final Clock clock;

    public record Login(User user, String accessToken, String refreshToken, Instant expiresAt) {}

    public AuthSessions(EntityManagerFactory emf, TokenService tokens, Clock clock) {
        this.database = emf.unwrap(SessionFactory.class);
        this.tokens = tokens;
        this.clock = clock;
    }

    public Login start(User user) {
        String secret = randomSecret();
        return database.fromTransaction(db -> {
            User account = db.find(User.class, user.getId(), LockModeType.PESSIMISTIC_READ);
            if (account == null) throw invalidSession();
            RefreshSession session = new RefreshSession(account, hash(secret), clock.instant());
            db.persist(session);
            return login(session, account, secret);
        });
    }

    public Login refresh(String cookie) {
        RefreshCredential credential = parse(cookie);
        if (credential == null) throw invalidSession();
        return database.fromTransaction(db -> {
            RefreshSession session = db.find(RefreshSession.class, credential.id(), LockModeType.PESSIMISTIC_WRITE);
            Instant now = clock.instant();
            if (!matches(session, credential) || !session.isActive(now)) throw invalidSession();
            String secret = randomSecret();
            session.renew(hash(secret), now);
            return login(session, session.getUser(), secret);
        });
    }

    public void logout(String cookie) {
        RefreshCredential credential = parse(cookie);
        if (credential == null) return;
        database.inTransaction(db -> {
            RefreshSession session = db.find(RefreshSession.class, credential.id(), LockModeType.PESSIMISTIC_WRITE);
            if (matches(session, credential)) db.remove(session);
        });
    }

    public boolean isSessionCookieForUser(String cookie, Long userId) {
        RefreshCredential credential = parse(cookie);
        if (credential == null) return false;
        return database.fromSession(db -> {
            RefreshSession session = db.find(RefreshSession.class, credential.id());
            return matches(session, credential) && session.getUser().getId().equals(userId);
        });
    }

    public User requireUser(Context ctx) {
        String authorization = ctx.header("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) throw invalidSession();
        TokenService.Access access;
        try {
            access = tokens.verifyToken(authorization.substring(7));
        } catch (JWTVerificationException | IllegalArgumentException e) {
            throw invalidSession();
        }
        return database.fromSession(db -> {
            RefreshSession session = db.find(RefreshSession.class, access.sessionId());
            if (session == null || !session.isActive(clock.instant()) || !session.getUser().getId().equals(access.userId())) {
                throw invalidSession();
            }
            return session.getUser();
        });
    }

    private Login login(RefreshSession session, User user, String secret) {
        return new Login(user, tokens.generateToken(user.getId(), session.getId()),
                session.getId() + "." + secret, session.getExpiresAt());
    }

    private record RefreshCredential(UUID id, String secret) {}

    private static RefreshCredential parse(String cookie) {
        if (cookie == null || cookie.length() != 80 || cookie.charAt(36) != '.') return null;
        try {
            return new RefreshCredential(UUID.fromString(cookie.substring(0, 36)), cookie.substring(37));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean matches(RefreshSession session, RefreshCredential credential) {
        return session != null && MessageDigest.isEqual(
                session.getTokenHash().getBytes(StandardCharsets.US_ASCII),
                hash(credential.secret()).getBytes(StandardCharsets.US_ASCII));
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static UnauthorizedResponse invalidSession() {
        return new UnauthorizedResponse("Din loginsession er udløbet. Log ind igen.");
    }
}
